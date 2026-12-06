package com.chipprbots.ethereum.consensus.blocks

import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.consensus.difficulty.DifficultyCalculator
import com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator
import com.chipprbots.ethereum.consensus.mining.MiningConfig
import com.chipprbots.ethereum.consensus.pow.blocks.Ommers
import com.chipprbots.ethereum.consensus.pow.blocks.OmmersSeqEnc
import com.chipprbots.ethereum.consensus.validators.std.MptListValidator.intByteArraySerializable
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefEmpty
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.ledger.BlockPreparator
import com.chipprbots.ethereum.ledger.BlockResult
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ledger.PreparedBlock
import com.chipprbots.ethereum.mpt.ByteArraySerializable
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteUtils.or

/** This is a skeleton for a generic [[com.chipprbots.ethereum.consensus.blocks.BlockGenerator BlockGenerator]].
  */
abstract class BlockGeneratorSkeleton(
    miningConfig: MiningConfig,
    difficultyCalc: DifficultyCalculator,
    _blockTimestampProvider: BlockTimestampProvider = DefaultBlockTimestampProvider
) extends TestBlockGenerator:

  protected val headerExtraData = miningConfig.headerExtraData

  protected val blockCacheSize = miningConfig.blockCacheSize

  // the last blocks prepared, newest first: blocks and their receipts, and no state (B-661)
  protected val cache: AtomicReference[List[PendingBlock]] = new AtomicReference(Nil)

  // the state the last block prepared left, held weakly: whoever serves the block holds it (B-661)
  private val lastPrepared: AtomicReference[Option[WeakReference[PendingBlockAndState]]] = new AtomicReference(None)

  protected def newBlockBody(transactions: Seq[SignedTransaction], x: X): BlockBody

  protected def defaultPrepareHeader(
      blockNumber: BigInt,
      parent: Block,
      beneficiary: Address,
      blockTimestamp: Timestamp,
      x: Ommers
  )(implicit blockchainConfig: BlockchainConfig): BlockHeader =
    BlockHeader(
      parentHash = parent.header.hash,
      ommersHash = BlockHash(ByteString(kec256(x.toBytes: Array[Byte]))),
      beneficiary = beneficiary.bytes,
      stateRoot = TrieRoot.Empty,
      // we are not able to calculate transactionsRoot here because we do not know if they will fail
      transactionsRoot = TrieRoot.Empty,
      receiptsRoot = TrieRoot.Empty,
      logsBloom = BloomFilter.Empty,
      difficulty = difficultyCalc.calculateDifficulty(blockNumber, blockTimestamp, parent.header),
      number = BlockNumber(blockNumber),
      gasLimit = GasAmount(calculateGasLimit(parent.header, blockNumber, blockTimestamp)),
      gasUsed = GasAmount.Zero,
      unixTimestamp = blockTimestamp,
      extraData = blockchainConfig.daoForkConfig
        .flatMap(daoForkConfig => daoForkConfig.getExtraData(blockNumber))
        .getOrElse(headerExtraData),
      mixHash = BlockHash(ByteString.empty),
      nonce = ByteString.empty,
      extraFields = baseFeeFields(blockNumber, blockTimestamp, parent.header)
    )

  /** The header field EIP-1559 adds: the base fee, from the parent, by the function block import's header validation
    * recomputes it with (`BlockHeaderValidatorSkeleton.validateBaseFee`). The gate is that validator's own,
    * `BlockchainConfig.isFeeMarketActive` (London on ETH, Olympia Zero on ETC), so the header has exactly the shape
    * import requires; before it the header is `HefEmpty`, byte for byte the header mined before. Transactions run
    * against this header, so BASEFEE and the miner's tip see the base fee import sees.
    *
    * go-ethereum's miner sets the base fee at the same point (miner/worker.go `prepareWork`: `header.BaseFee =
    * eip1559.CalcBaseFee(config, parent)`), and its seal hash covers it, as `BlockHeader.getEncodedWithoutNonce` does.
    */
  private def baseFeeFields(blockNumber: BigInt, blockTimestamp: Timestamp, parent: BlockHeader)(implicit
      blockchainConfig: BlockchainConfig
  ): HeaderExtraFields =
    if blockchainConfig.isFeeMarketActive(blockNumber, blockTimestamp) then
      HefPostOlympia(BaseFeeCalculator.calcBaseFee(parent, blockchainConfig))
    else HefEmpty

  protected def prepareHeader(
      blockNumber: BigInt,
      parent: Block,
      beneficiary: Address,
      blockTimestamp: Timestamp,
      x: X
  )(implicit blockchainConfig: BlockchainConfig): BlockHeader

  // scalastyle:off parameter.number
  /** Prepares the block on `parent`. Its timestamp is the clock's second, or `timestamp` where one is given: a block
    * built again for the same head keeps the timestamp of the first (core-geth's `newWorkLoop` reuses the `timestamp`
    * of the head on each recommit), so that its difficulty is the same.
    */
  protected def prepareBlock(
      evmCodeStorage: EvmCodeStorage,
      parent: Block,
      transactions: Seq[SignedTransaction],
      beneficiary: Address,
      blockNumber: BigInt,
      blockPreparator: BlockPreparator,
      x: X,
      initialWorldStateBeforeExecution: Option[InMemoryWorldStateProxy],
      timestamp: Option[Timestamp] = None
  )(implicit blockchainConfig: BlockchainConfig): PendingBlockAndState =

    // The timestamp is chosen first, and every fork gate below reads it with the block number (spec 032 FR-005): the
    // header's shape and base fee (baseFeeFields), the transactions' tip filter, and the execution's EVM config, which
    // `blockPreparator` reads off this header. A fork from Bastion on may activate by timestamp, so re-stamping the
    // block after a gate ran would build a header and an execution of two different forks.
    val blockTimestamp = timestamp.getOrElse(Timestamp(blockTimestampProvider.getEpochSecond))
    val header = prepareHeader(blockNumber, parent, beneficiary, blockTimestamp, x)
    // The base fee the transactions are filtered against is the template header's own (proposer-import-parity Rule 1):
    // the value import recomputes and BASEFEE reads, and none where the header has no fee market. It was a second
    // `calcBaseFee(parent)`, the same value wherever the filter read it.
    val blockBaseFee = header.baseFee.getOrElse(BigInt(0))
    val transactionsForBlock =
      prepareTransactions(transactions, header.gasLimit, blockBaseFee, header.number.value, header.unixTimestamp)
    val body = newBlockBody(transactionsForBlock, x)
    val block = Block(header, body)

    blockPreparator.prepareBlock(evmCodeStorage, block, parent.header, initialWorldStateBeforeExecution) match
      case PreparedBlock(prepareBlock, blockResult @ BlockResult(_, _, _, receipts, _, _), stateRoot, updatedWorld) =>
        // EIP-8037: the header reports max(execution, state), which `BlockResult.gasUsed` derives.
        val gasUsed = blockResult.gasUsed
        val receiptsLogs: Seq[Array[Byte]] =
          BloomFilter.Empty.toArray +: receipts.map(_.logsBloomFilter.toArray)
        val bloomFilter = ByteString(or(receiptsLogs*))

        PendingBlockAndState(
          PendingBlock(
            block.copy(
              header = block.header.copy(
                transactionsRoot =
                  TrieRoot(buildMpt(prepareBlock.body.transactionList, SignedTransaction.byteArraySerializable)),
                stateRoot = TrieRoot(stateRoot),
                receiptsRoot = TrieRoot(buildMpt(receipts, Receipt.byteArraySerializable)),
                logsBloom = BloomFilter(bloomFilter),
                gasUsed = GasAmount(gasUsed)
              ),
              body = prepareBlock.body
            ),
            receipts
          ),
          updatedWorld
        )

  /** The transactions of the block at (`blockNumber`, `blockTimestamp`), in the order they are tried. Every argument is
    * required: these are the coordinates of the block being built, and a default (block 0, timestamp 0) would silently
    * select the rules of a block before every fork, a timestamp-activated ETC fork included.
    */
  protected def prepareTransactions(
      transactions: Seq[SignedTransaction],
      blockGasLimit: GasAmount,
      blockBaseFee: BigInt,
      blockNumber: BigInt,
      blockTimestamp: Timestamp
  )(implicit blockchainConfig: BlockchainConfig): Seq[SignedTransaction] =

    // Filter out txs with effectiveTip < minTip before sorting, from London on ETH (the header's own gate,
    // baseFeeFields). Never on ETC: ECIP-1122's floor was Olympia's, retired in spec 032 slice 6
    // (BlockGeneratorSkeleton.minTipApplies). Before the fee market a header has no base fee; legacy txs are priced by
    // gasPrice alone, so an un-gated filter would (a) drop legitimate legacy txs and (b) in block production, desync
    // the tx list from a pre-sealed header (→ HeaderPoWError).
    val filterByMinTip = BlockGeneratorSkeleton.minTipApplies(blockNumber, blockTimestamp)
    val eligibleTransactions =
      if !filterByMinTip then transactions
      else
        transactions.filter { tx =>
          val effectiveTip =
            com.chipprbots.ethereum.domain.Transaction.effectiveGasPrice(tx.tx, Some(blockBaseFee)) - blockBaseFee
          effectiveTip >= blockchainConfig.minTip
        }

    val sortedTransactions: Seq[SignedTransaction] = eligibleTransactions
      // should be safe to call get as we do not insert improper transactions to pool.
      .flatMap(tx => SignedTransaction.getSender(tx).map(sender => (sender, tx)))
      .groupBy(_._1)
      .view
      .mapValues(_.map(_._2))
      .values
      .toList
      .flatMap { txsFromSender =>
        val ordered = txsFromSender
          .sortBy(-_.tx.gasPrice.value)
          .sortBy(_.tx.nonce)
          .foldLeft(Seq.empty[SignedTransaction]) { case (txs, tx) =>
            if txs.exists(_.tx.nonce == tx.tx.nonce) then txs
            else txs :+ tx
          }
          .takeWhile(_.tx.gasLimit <= blockGasLimit)
        ordered.headOption.map(_.tx.gasPrice -> ordered)
      }
      .sortBy { case (gasPrice, _) => gasPrice }
      .reverse
      .flatMap { case (_, txs) => txs }

    val transactionsForBlock: Seq[SignedTransaction] = sortedTransactions
      .scanLeft((GasAmount.Zero, None: Option[SignedTransaction])) { case ((accumulatedGas, _), stx) =>
        (accumulatedGas + stx.tx.gasLimit, Some(stx))
      }
      .collect { case (gas, Some(stx)) => (gas, stx) }
      .takeWhile { case (gas, _) => gas <= blockGasLimit }
      .map { case (_, stx) => stx }

    transactionsForBlock

  /** Calculates the gas limit for the block at (`blockNumber`, `blockTimestamp`) on `parent`, converging toward the
    * target at ±1/1024 per block.
    *
    * Both inputs are judged at the template's own (number, timestamp) (spec 032 FR-005, B-706), as block import judges
    * the header: a fork from Bastion on may activate by timestamp.
    *   - The parent limit it moves from is import's, `BlockchainConfig.gasLimitParentFor`: scaled by the fee market's
    *     elasticity at its activation (London's 2 on ETH; 1 on Olympia Zero), the value
    *     `BlockHeaderValidatorSkeleton.validateGasLimit` bounds the child by (proposer-import parity, Rule 1).
    *     go-ethereum's miner does the same (`prepareWork`: `parentGasLimit * ElasticityMultiplier` before London).
    *   - The target is the fork schedule's, `BlockchainConfig.gasLimitTargetAt`. When it returns Some(target), it is
    *     authoritative — the operator's gas-limit-target config is ignored entirely for this fork era. When None, falls
    *     back to miningConfig.gasLimitTarget. A miner with a stale operator config (e.g. gas-limit-target = 8M)
    *     therefore converges toward a fork's target from its activation without any config change.
    *
    * The algorithm matches core-geth's CalcGasLimit() and besu's OlympiaTargetingGasLimitCalculator.
    */
  protected def calculateGasLimit(parent: BlockHeader, blockNumber: BigInt, blockTimestamp: Timestamp)(implicit
      blockchainConfig: BlockchainConfig
  ): BigInt =
    val target = blockchainConfig
      .gasLimitTargetAt(blockNumber, blockTimestamp)
      .getOrElse(miningConfig.gasLimitTarget)
    val parentGas = blockchainConfig.gasLimitParentFor(parent, blockNumber, blockTimestamp).value
    // Arithmetic lives in GasLimitCalculator so the ETC miner and the ETH testing block builder
    // cannot drift apart. Target resolution stays here — it is ETC fork-schedule specific.
    GasLimitCalculator.calcGasLimit(parentGas, target)

  protected def buildMpt[K](entities: Seq[K], vSerializable: ByteArraySerializable[K]): ByteString =
    val stateStorage = StateStorage.getReadOnlyStorage(EphemDataSource())
    val mpt = MerklePatriciaTrie[Int, K](
      source = stateStorage
    )(using intByteArraySerializable, vSerializable)
    val hash = entities.zipWithIndex.foldLeft(mpt) { case (trie, (value, key)) => trie.put(key, value) }.getRootHash
    ByteString(hash)

  def blockTimestampProvider: BlockTimestampProvider = _blockTimestampProvider

  /** The clock's second, by this generator's timestamp provider. */
  protected def clockSecond: Long = blockTimestampProvider.getEpochSecond

  /** This function returns the block currently being mined block with highest timestamp
    */
  def getPendingBlock: Option[PendingBlock] =
    val pendingBlocks = cache.get()
    if pendingBlocks.isEmpty then None
    else Some(pendingBlocks.maxBy(_.block.header.unixTimestamp))

  /** The block prepared last with the state its preparation left, for as long as something else holds that state: the
    * node's pending source keeps the world of the block it serves, and a generator that kept every one it made would
    * hold the layer each was built on, and what it wrote, for as long as it kept the block (B-661). A block whose state
    * nobody holds is no longer answered here, and is still in [[getPendingBlock]].
    */
  def getPendingBlockAndState: Option[PendingBlockAndState] =
    lastPrepared.get.flatMap(ref => Option(ref.get))

  /** Keeps a block just prepared: the last `block-cache-size` of them, as blocks and receipts, which are all that
    * [[getPendingBlock]] reads, and the state of the last one weakly ([[getPendingBlockAndState]]). The state of a
    * block is a world over a layer of its build's own, and the readers of the pending block read it from the source
    * that serves the block, which holds it for as long as it serves it (B-661).
    */
  protected def remember(prepared: PendingBlockAndState): Unit =
    cache.updateAndGet((t: List[PendingBlock]) => (prepared.pendingBlock :: t).take(blockCacheSize))
    lastPrepared.set(Some(new WeakReference(prepared)))

object BlockGeneratorSkeleton:

  /** Whether the miner drops transactions whose tip is below `minTip`. ETH: from London (the fee market). ETC: never.
    * ECIP-1122's floor was the Olympia block's, and Olympia is retired (spec 032 slice 6); Olympia Zero's fee market
    * (ECIPs PR #592) leaves zero-price inclusion to miner policy (slice 4 review W1), and the fee-policy fork that will
    * carry ECIP-1122 is out of spec 032's scope. The pool's ETC floor is 1 wei to match (`TxAdmission.tipRejection`).
    */
  def minTipApplies(blockNumber: BigInt, blockTimestamp: Timestamp)(implicit
      blockchainConfig: BlockchainConfig
  ): Boolean =
    blockchainConfig.networkType == com.chipprbots.ethereum.utils.NetworkType.ETH &&
      blockchainConfig.isFeeMarketActive(blockNumber, blockTimestamp)
