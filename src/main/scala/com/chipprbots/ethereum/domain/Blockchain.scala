package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.consensus.ReorgStateHandler
import com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate
import com.chipprbots.ethereum.db.storage.*
import com.chipprbots.ethereum.domain
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.jsonrpc.ProofService.StorageProof
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxyStorage
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.utils.ByteStringUtils
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.vm.Storage
import com.chipprbots.ethereum.vm.WorldStateProxy

/** Entity to be used to persist and query Blockchain related objects (blocks, transactions, ommers)
  */
trait Blockchain:

  type S <: Storage[S]
  type WS <: WorldStateProxy[WS, S]

  /** The value at `position` in the storage of `address`.
    *
    * A storage trie is read under its account (spec 018 Track C): on a position-keyed store a storage root says nothing
    * about where its trie is, and two accounts with the same storage hold two tries.
    *
    * @param state
    *   the state the account was read from ([[BlockchainReader.stateAt]]): the account and its storage are read from
    *   the same state, or a state that moved between the two reads would answer for two blocks
    * @param storageRoot
    *   the account's storage root in that state
    */
  def getAccountStorageAt(
      state: MptStorage,
      address: Address,
      storageRoot: ByteString,
      position: BigInt,
      ethCompatibleStorage: Boolean
  ): ByteString

  /** The value at `position` in the storage of `address`, with its proof: the path from the storage root to the last
    * matching node. `state` and `storageRoot` as for [[getAccountStorageAt]].
    */
  def getStorageProofAt(
      state: MptStorage,
      address: Address,
      storageRoot: ByteString,
      position: BigInt,
      ethCompatibleStorage: Boolean
  ): StorageProof

  /** The storage of a block executed with nothing staged: none in a node, where the call is refused. Only the tests'
    * reference execution, over states by hash, has one.
    */
  def getBackingMptStorage(blockNumber: BigInt): MptStorage

  /** The same for an execution that commits nothing. */
  def getReadOnlyMptStorage(): MptStorage

  /** Removes a block, and moves the best block to its parent where it was the best. Refused on the unified state
    * layout, where the best block moves only with the state: see [[removeChainForNewGenesis]].
    */
  def removeBlock(hash: BlockHash): Unit

  /** Removes every block of the chain, from the best down to the genesis, before test mode sets a new genesis
    * (`test_setChainParams`, a rewind to the genesis). On the unified state layout only where the state may be
    * destroyed (test mode), and only with it: the caller destroys the state next.
    */
  def removeChainForNewGenesis(): Unit

class BlockchainImpl(
    protected val blockHeadersStorage: BlockHeadersStorage,
    protected val blockBodiesStorage: BlockBodiesStorage,
    protected val blockNumberMappingStorage: BlockNumberMappingStorage,
    protected val receiptStorage: ReceiptStorage,
    protected val chainWeightStorage: ChainWeightStorage,
    protected val transactionMappingStorage: TransactionMappingStorage,
    protected val appStateStorage: AppStateStorage,
    blockchainReader: BlockchainReader,
    pathState: Option[pathstate.PathStateStorage] = None
) extends Blockchain
    with ReorgStateHandler
    with Logger:

  override def getAccountStorageAt(
      state: MptStorage,
      address: Address,
      storageRoot: ByteString,
      position: BigInt,
      ethCompatibleStorage: Boolean
  ): ByteString =
    val bigIntValue = storageOf(state, address, storageRoot, ethCompatibleStorage).get(position).getOrElse(BigInt(0))
    val byteArrayValue = bigIntValue.toByteArray

    // BigInt.toArray actually might return one more byte than necessary because it adds a sign bit, which in our case
    // will always be 0. This would add unwanted 0 bytes and might cause the value to be 33 byte long while an EVM
    // word is 32 byte long.
    if bigIntValue != 0 then ByteString(byteArrayValue.dropWhile(_ == 0))
    else ByteString(byteArrayValue)

  override def getStorageProofAt(
      state: MptStorage,
      address: Address,
      storageRoot: ByteString,
      position: BigInt,
      ethCompatibleStorage: Boolean
  ): StorageProof =
    val slots = storageOf(state, address, storageRoot, ethCompatibleStorage)
    val value: Option[BigInt] = slots.get(position)
    val proof: Option[Vector[MptNode]] = slots.getProof(position)
    StorageProof(position, value, proof)

  /** The storage trie of `address`, over the view of `state` that is under that account. */
  private def storageOf(
      state: MptStorage,
      address: Address,
      storageRoot: ByteString,
      ethCompatibleStorage: Boolean
  ): MerklePatriciaTrie[BigInt, BigInt] =
    val nodes = state.forOwner(Some(InMemoryWorldStateProxy.storageOwner(address)))
    if ethCompatibleStorage then domain.EthereumUInt256Mpt.storageMpt(storageRoot, nodes)
    else domain.ArbitraryIntegerMpt.storageMpt(storageRoot, nodes)

  /** Refused (spec 018 data-model 7.6): the state has one writer, the staged commit, and no store beside it that an
    * execution with nothing staged could write or read.
    */
  def getBackingMptStorage(blockNumber: BigInt): MptStorage =
    throw new IllegalStateException(
      s"Block $blockNumber is executed with nothing staged, on the unified state layout: " +
        "every execution there runs on a staged layer or on a view"
    )

  def getReadOnlyMptStorage(): MptStorage =
    throw new IllegalStateException(
      "A state is asked for with no block named, on the unified state layout: every read there is of a block's state"
    )

  /** State storage for executing the block of `header`, its writes held back until committed. See [[StagedBlockState]].
    *
    * By the header: the unified layout stages a block over its parent's state, which it finds by the parent's hash, and
    * holds what the block wrote to the state root the header carries.
    */
  def stageBlockState(header: BlockHeader): StagedBlockState = staging(header, apart = false)

  /** [[stageBlockState]] for a block whose state is committed apart from the block ([[StagedBlockState.commitApart]]):
    * a payload executed ahead of the head. On the unified layout its parent may be any block whose state is held: the
    * anchor, an executed block kept beside it, a block behind it that the changeset records lead to, or a block on a
    * fork from one of those (spec 018 C4d part 2a).
    */
  def stageBlockStateApart(header: BlockHeader): StagedBlockState = staging(header, apart = true)

  private def staging(header: BlockHeader, apart: Boolean): StagedBlockState =
    val state = pathState.getOrElse(
      throw new IllegalStateException(
        s"Block ${header.number.value} cannot be executed: this chain was made without a state store"
      )
    )
    new pathstate.PathStagedBlock(
      state,
      refOf(header),
      () => blockchainReader.getBlockHeaderByHash(header.parentHash).map(refOf),
      apart
    )

  private def refOf(header: BlockHeader): pathstate.BlockRef =
    pathstate.BlockRef(header.hash.value, header.number.value, header.stateRoot.value)

  /** Nothing: the state moves with the head, by its own records. */
  override def abandonBlockStates(blocks: Seq[(BigInt, ByteString)]): Unit = ()
  override def readoptBlockStates(blocks: Seq[(BigInt, ByteString)]): Unit = ()

  private def removeBlockNumberMapping(number: BigInt): DataSourceBatchUpdate =
    blockNumberMappingStorage.remove(number)

  override def removeBlock(blockHash: BlockHash): Unit =
    if pathState.isDefined then
      throw new IllegalStateException(
        s"Block ${ByteStringUtils.hash2string(blockHash.value)} cannot be removed on the unified state layout: removing " +
          "it moves the best block without the state, which moves only with a move of its head"
      )
    // under the head's lock (B-511): its look at the index and the best block, and its write of both, are one step that a
    // fork choice is not between
    CanonicalHeadLock.held(s"the removal of block ${ByteStringUtils.hash2string(blockHash.value)}")(
      removeAnyLayout(blockHash)
    )

  override def removeChainForNewGenesis(): Unit =
    pathState.flatMap(_.refusalToDestroyState()).foreach(refused => throw new IllegalStateException(refused))
    (blockchainReader.getBestBlockNumber to BigInt(0) by -1).foreach { number =>
      blockchainReader.getBlockHeaderByNumber(number).foreach(header => removeAnyLayout(header.hash))
    }

  private def removeAnyLayout(blockHash: BlockHash): Unit =
    val maybeBlock = blockchainReader.getBlockByHash(blockHash)

    maybeBlock match
      case Some(block) => removeBlock(block)
      case None =>
        log.warn(
          s"Attempted removing block with hash ${ByteStringUtils.hash2string(blockHash.value)} that we don't have"
        )

  private def removeBlock(block: Block): Unit =
    val blockHash = block.hash

    log.debug(s"Trying to remove block ${block.idTag}")

    val txList = block.body.transactionList

    val blockNumberMappingUpdates =
      if blockchainReader.getHashByBlockNumber(blockchainReader.getBestBranch, block.number.value).contains(blockHash)
      then removeBlockNumberMapping(block.number.value)
      else blockNumberMappingStorage.emptyBatchUpdate

    val potentialNewBestBlockNumber: BigInt = (block.number.value - 1).max(0)
    val potentialNewBestBlockHash: ByteString = block.header.parentHash.value

    val bestBlockNumberUpdates =
      if appStateStorage.getBestBlockNumber() > potentialNewBestBlockNumber then
        appStateStorage.putBestBlockInfo(BlockInfo(potentialNewBestBlockHash, potentialNewBestBlockNumber))
      else appStateStorage.emptyBatchUpdate

    blockHeadersStorage
      .remove(blockHash.value)
      .and(blockBodiesStorage.remove(blockHash.value))
      .and(chainWeightStorage.remove(blockHash.value))
      .and(receiptStorage.remove(blockHash.value))
      .and(removeTxsLocations(txList))
      .and(blockNumberMappingUpdates)
      .and(bestBlockNumberUpdates)
      .commit()

    log.debug(
      "Removed block with hash {}. New best block number - {}",
      ByteStringUtils.hash2string(blockHash.value),
      potentialNewBestBlockNumber
    )

  private def removeTxsLocations(stxs: Seq[SignedTransaction]): DataSourceBatchUpdate =
    stxs.map(_.hash.value).foldLeft(transactionMappingStorage.emptyBatchUpdate) { case (updates, hash) =>
      updates.and(transactionMappingStorage.remove(hash))
    }

  override type S = InMemoryWorldStateProxyStorage
  override type WS = InMemoryWorldStateProxy

trait BlockchainStorages:
  val blockHeadersStorage: BlockHeadersStorage
  val blockBodiesStorage: BlockBodiesStorage
  val blockNumberMappingStorage: BlockNumberMappingStorage
  val receiptStorage: ReceiptStorage

  /** EIP-7928: the block access list of every Amsterdam block that validated here, by block hash. */
  val blockAccessListStorage: BlockAccessListStorage
  val evmCodeStorage: EvmCodeStorage
  val chainWeightStorage: ChainWeightStorage
  val transactionMappingStorage: TransactionMappingStorage
  val appStateStorage: AppStateStorage

  /** The state, position-keyed (spec 018 Track C). Every node has it; the records of a test's reference run do not. */
  def pathStateStorage: Option[pathstate.PathStateStorage] = None

object BlockchainImpl:
  def apply(
      storages: BlockchainStorages,
      blockchainReader: BlockchainReader
  ): BlockchainImpl =
    new BlockchainImpl(
      blockHeadersStorage = storages.blockHeadersStorage,
      blockBodiesStorage = storages.blockBodiesStorage,
      blockNumberMappingStorage = storages.blockNumberMappingStorage,
      receiptStorage = storages.receiptStorage,
      chainWeightStorage = storages.chainWeightStorage,
      transactionMappingStorage = storages.transactionMappingStorage,
      appStateStorage = storages.appStateStorage,
      blockchainReader = blockchainReader,
      pathState = storages.pathStateStorage
    )
