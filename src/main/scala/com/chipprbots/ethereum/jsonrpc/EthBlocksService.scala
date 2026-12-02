package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import cats.effect.IO

import scala.annotation.unused

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.consensus.engine.ForkChoiceManager
import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeaderImplicits.BlockHeaderEnc
import com.chipprbots.ethereum.ledger.BlockQueue
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.NetworkType

object EthBlocksService:
  case class BestBlockNumberRequest()
  case class BestBlockNumberResponse(bestBlockNumber: BigInt)

  case class TxCountByBlockHashRequest(blockHash: ByteString)
  case class TxCountByBlockHashResponse(txsQuantity: Option[Int])

  case class BlockByBlockHashRequest(blockHash: ByteString, fullTxs: Boolean)
  case class BlockByBlockHashResponse(blockResponse: Option[BaseBlockResponse])

  case class HeaderByHashRequest(blockHash: ByteString)
  case class HeaderByHashResponse(headerResponse: Option[BaseBlockResponse])

  case class HeaderByNumberRequest(block: BlockParam)
  case class HeaderByNumberResponse(headerResponse: Option[BaseBlockResponse])

  case class BlockByNumberRequest(block: BlockParam, fullTxs: Boolean)
  case class BlockByNumberResponse(blockResponse: Option[BaseBlockResponse])

  case class GetBlockTransactionCountByNumberRequest(block: BlockParam)
  case class GetBlockTransactionCountByNumberResponse(result: BigInt)

  case class UncleByBlockHashAndIndexRequest(blockHash: ByteString, uncleIndex: BigInt)
  case class UncleByBlockHashAndIndexResponse(uncleBlockResponse: Option[BaseBlockResponse])

  case class UncleByBlockNumberAndIndexRequest(block: BlockParam, uncleIndex: BigInt)
  case class UncleByBlockNumberAndIndexResponse(uncleBlockResponse: Option[BaseBlockResponse])

  case class GetUncleCountByBlockNumberRequest(block: BlockParam)
  case class GetUncleCountByBlockNumberResponse(result: BigInt)

  case class GetUncleCountByBlockHashRequest(blockHash: ByteString)
  case class GetUncleCountByBlockHashResponse(result: BigInt)

  case class GetBlockReceiptsRequest(block: BlockParam)
  case class GetBlockReceiptsResponse(receipts: Option[Seq[TransactionReceiptResponse]])

  case class FeeHistoryRequest(blockCount: BigInt, newestBlock: BlockParam, rewardPercentiles: Option[Seq[Double]])
  case class FeeHistoryResponse(
      oldestBlock: BigInt,
      baseFeePerGas: Seq[BigInt],
      gasUsedRatio: Seq[Double],
      reward: Option[Seq[Seq[BigInt]]],
      baseFeePerBlobGas: Seq[BigInt],
      blobGasUsedRatio: Seq[Double]
  )

  /** Gas-weighted percentile of effective priority fees within one block (go-ethereum `eth/gasprice/feehistory.go`).
    *
    * Transactions are ordered by tip ascending; for each percentile `p` the result is the tip of the first transaction
    * whose cumulative gas reaches `blockGasUsed * p / 100`, or the highest tip if none does. A block without
    * transactions yields zeros.
    *
    * @param txs
    *   (effective priority fee per gas, gas used) for each transaction in the block
    */
  def percentileRewards(txs: Seq[(BigInt, BigInt)], blockGasUsed: BigInt, percentiles: Seq[Double]): Seq[BigInt] =
    if txs.isEmpty then percentiles.map(_ => BigInt(0))
    else
      val sorted = txs.sortBy(_._1)
      val cumulativeGas = sorted.map(_._2).scanLeft(BigInt(0))(_ + _).tail
      percentiles.map { p =>
        val threshold = (BigDecimal(blockGasUsed) * BigDecimal(p) / BigDecimal(100)).toBigInt
        val idx = cumulativeGas.indexWhere(_ >= threshold)
        sorted(if idx < 0 then sorted.size - 1 else idx)._1
      }

  case class MaxPriorityFeePerGasRequest()
  case class MaxPriorityFeePerGasResponse(maxPriorityFeePerGas: BigInt)

  case class BlobBaseFeeRequest()
  case class BlobBaseFeeResponse(blobBaseFee: BigInt)

  case class BaseFeeRequest()
  case class BaseFeeResponse(baseFee: BigInt)

  case class GetRawBlockRequest(block: BlockParam)
  case class GetRawBlockResponse(rawBlock: Option[ByteString])

  case class GetRawHeaderRequest(block: BlockParam)
  case class GetRawHeaderResponse(rawHeader: Option[ByteString])

  case class GetRawReceiptsRequest(block: BlockParam)
  case class GetRawReceiptsResponse(rawReceipts: Option[Seq[ByteString]])

  case class CapabilitiesRequest()

  /** A single resource's effective retention policy, as reported by `eth_capabilities`.
    *
    * @param oldestBlock
    *   the oldest block number for which this resource is still available.
    * @param deleteStrategy
    *   `Some(retentionBlocks)` when the resource is pruned on a sliding window, `None` when the node retains it
    *   indefinitely (archive pruning, or a resource type this node never prunes).
    */
  case class CapabilitiesResource(disabled: Boolean, oldestBlock: BigInt, deleteStrategy: Option[BigInt])
  case class CapabilitiesResponse(
      headNumber: BigInt,
      headHash: ByteString,
      state: CapabilitiesResource,
      tx: CapabilitiesResource,
      logs: CapabilitiesResource,
      receipts: CapabilitiesResource,
      blocks: CapabilitiesResource,
      stateproofs: CapabilitiesResource
  )

class EthBlocksService(
    val blockchain: Blockchain,
    val blockchainReader: BlockchainReader,
    val mining: Mining,
    val blockQueue: BlockQueue,
    private val _forkChoiceManagerOpt: Option[ForkChoiceManager] = None,
    private val pruningMode: com.chipprbots.ethereum.db.storage.pruning.PruningMode =
      com.chipprbots.ethereum.db.storage.pruning.PruningMode.ArchivePruning,
    // Plain (non-`given`) constructor param, injectable by tests — e.g. to exercise the Olympia-activated
    // branch of eth_baseFee without needing a live chain past the fork block. `given` class members are
    // final in Scala 3 and cannot be overridden by subclassing, so this can't be a `given` itself and
    // remain testable — instead it backs an anonymous `given` below for the implicit call sites in this
    // class (TransactionReceiptResponse, SignedTransaction.getSender) that require one in scope.
    val blockchainConfig: BlockchainConfig = Config.blockchains.blockchainConfig,
    // NodeBuilder passes the node's one oracle (shared with EthTxService); tests get their own
    gasPriceOracleOpt: Option[GasPriceOracle] = None,
    // where "pending" comes from (B-624): NodeBuilder passes the node's one source; a test that needs none has none
    val pendingSource: PendingSource = PendingSource.Unavailable
) extends ResolveBlock:
  final override def forkChoiceManagerOpt: Option[ForkChoiceManager] = _forkChoiceManagerOpt
  import EthBlocksService.*

  given BlockchainConfig = blockchainConfig

  /** The gas price oracle behind eth_maxPriorityFeePerGas; its settings also bound eth_feeHistory. */
  lazy val gasPriceOracle: GasPriceOracle =
    gasPriceOracleOpt.getOrElse(new GasPriceOracle(blockchainReader, GasPriceOracle.defaultConfig))

  /** ETH-family chains must not emit `totalDifficulty` — execution-apis dropped it from the Block schema after the
    * merge, and rpc-compat compares the object exactly. ETC is PoW and still reports it, so this is a gate rather than
    * a removal. See EthBlocksJsonMethodsImplicits for the measured impact.
    */
  private def emitTotalDifficulty: Boolean = blockchainConfig.networkType != NetworkType.ETH

  /** eth_blockNumber that returns the number of most recent block.
    *
    * @return
    *   Current block number the client is on.
    */
  def bestBlockNumber(@unused req: BestBlockNumberRequest): ServiceResponse[BestBlockNumberResponse] = IO {
    Right(BestBlockNumberResponse(blockchainReader.getBestBlockNumber))
  }

  /** Implements the eth_getBlockTransactionCountByHash method that fetches the number of txs that a certain block has.
    *
    * @param request
    *   with the hash of the block requested
    * @return
    *   the number of txs that the block has or None if the client doesn't have the block requested
    */
  def getBlockTransactionCountByHash(request: TxCountByBlockHashRequest): ServiceResponse[TxCountByBlockHashResponse] =
    IO {
      cutoffFirstByHash(request.blockHash).map { _ =>
        val txsCount = blockchainReader.getBlockBodyByHash(BlockHash(request.blockHash)).map(_.transactionList.size)
        TxCountByBlockHashResponse(txsCount)
      }
    }

  /** Implements the eth_getBlockByHash method that fetches a requested block.
    *
    * @param request
    *   with the hash of the block requested
    * @return
    *   the block requested or None if the client doesn't have the block
    */
  def getByBlockHash(request: BlockByBlockHashRequest): ServiceResponse[BlockByBlockHashResponse] = IO {
    cutoffFirstByHash(request.blockHash).map(_ => blockByHash(request))
  }

  private def blockByHash(request: BlockByBlockHashRequest): BlockByBlockHashResponse =
    val BlockByBlockHashRequest(blockHash, fullTxs) = request
    val blockOpt =
      blockchainReader.getBlockByHash(BlockHash(blockHash)).orElse(blockQueue.getBlockByHash(BlockHash(blockHash)))
    val weight = blockchainReader
      .getChainWeightByHash(BlockHash(blockHash))
      .orElse(blockQueue.getChainWeightByHash(BlockHash(blockHash)))

    // Hide engine-API optimistic blocks (ACCEPTED with unknown parent, stored via
    // storeBlockByHashOnly) — they skip the number→hash mapping and haven't been executed.
    // Exposing them via eth_getBlockByHash breaks hive's "Invalid NewPayload, ParentHash" test,
    // which expects the altered payload to NOT be queryable. A block is "exposed" if either
    // (a) it lives at its advertised number in the canonical index, or (b) it's a known
    // sidechain (has receipts stored, i.e. was fully executed on the fork-choice sidechain path).
    val isExposed = blockOpt.exists { b =>
      blockchainReader.getBlockHeaderByNumber(b.header.number.value).exists(_.hash == b.header.hash) ||
      blockchainReader.getReceiptsByHash(b.header.hash).isDefined
    }
    val blockResponseOpt =
      if !isExposed then None
      else
        blockOpt.map(block =>
          BlockResponse(block, weight, fullTxs = fullTxs, emitTotalDifficulty = emitTotalDifficulty)
        )
    BlockByBlockHashResponse(blockResponseOpt)

  /** Implements the eth_getBlockByNumber method that fetches a requested block.
    *
    * @param request
    *   with the block requested (by it's number or by tag)
    * @return
    *   the block requested or None if the client doesn't have the block
    */
  def getBlockByNumber(request: BlockByNumberRequest): ServiceResponse[BlockByNumberResponse] = IO {
    val BlockByNumberRequest(blockParam, fullTxs) = request
    lazy val blockResponseOpt =
      resolveBlock(blockParam).toOption.map { case ResolvedBlock(block, pending) =>
        val weight = blockchainReader.getChainWeightByHash(block.header.hash)
        BlockResponse(
          block,
          weight,
          fullTxs = fullTxs,
          pendingBlock = pending.isDefined,
          emitTotalDifficulty = emitTotalDifficulty
        )
      }
    cutoffFirst(blockParam).map(_ => BlockByNumberResponse(blockResponseOpt))
  }

  /** Implements eth_getHeaderByHash: the block header as the eth_getBlockByHash object minus the body-derived fields
    * (see the encoder), or None for an unknown or non-exposed hash. Same exposure rule as getByBlockHash.
    */
  def getHeaderByHash(request: HeaderByHashRequest): ServiceResponse[HeaderByHashResponse] = IO {
    val hash = BlockHash(request.blockHash)
    val headerOpt = blockchainReader.getBlockHeaderByHash(hash).orElse(blockQueue.getBlockByHash(hash).map(_.header))
    val isExposed = headerOpt.exists { h =>
      blockchainReader.getBlockHeaderByNumber(h.number.value).exists(_.hash == h.hash) ||
      blockchainReader.getReceiptsByHash(h.hash).isDefined
    }
    val response =
      if !isExposed then None
      else headerOpt.map(h => BlockResponse(Block(h, BlockBody(Nil, Nil)), emitTotalDifficulty = false))
    Right(HeaderByHashResponse(response))
  }

  /** Implements eth_getHeaderByNumber (number or latest/safe/finalized/earliest/pending tag). */
  def getHeaderByNumber(request: HeaderByNumberRequest): ServiceResponse[HeaderByNumberResponse] = IO {
    // by header, as geth's HeaderByNumber: a block whose body is not on disk (below a SNAP pivot) still has its header
    val response = resolveHeader(request.block).toOption.map { case ResolvedHeader(header, pending) =>
      BlockResponse(
        Block(header, BlockBody(Nil, Nil)),
        pendingBlock = pending.isDefined,
        emitTotalDifficulty = false
      )
    }
    Right(HeaderByNumberResponse(response))
  }

  def getBlockTransactionCountByNumber(
      req: GetBlockTransactionCountByNumberRequest
  ): ServiceResponse[GetBlockTransactionCountByNumberResponse] =
    IO {
      cutoffFirst(req.block).flatMap { _ =>
        resolveBlock(req.block).map { case ResolvedBlock(block, _) =>
          GetBlockTransactionCountByNumberResponse(block.body.transactionList.size)
        }
      }
    }

  /** Implements the eth_getUncleByBlockHashAndIndex method that fetches an uncle from a certain index in a requested
    * block.
    *
    * @param request
    *   with the hash of the block and the index of the uncle requested
    * @return
    *   the uncle that the block has at the given index or None if the client doesn't have the block or if there's no
    *   uncle in that index
    */
  def getUncleByBlockHashAndIndex(
      request: UncleByBlockHashAndIndexRequest
  ): ServiceResponse[UncleByBlockHashAndIndexResponse] = IO {
    val UncleByBlockHashAndIndexRequest(blockHash, uncleIndex) = request
    lazy val uncleHeaderOpt = blockchainReader
      .getBlockBodyByHash(BlockHash(blockHash))
      .flatMap { body =>
        if uncleIndex >= 0 && uncleIndex < body.uncleNodesList.size then
          Some(body.uncleNodesList.apply(uncleIndex.toInt))
        else None
      }
    lazy val weight = uncleHeaderOpt.flatMap(uncleHeader => blockchainReader.getChainWeightByHash(uncleHeader.hash))

    // The block in the response will not have any txs or uncles
    lazy val uncleBlockResponseOpt = uncleHeaderOpt.map { uncleHeader =>
      BlockResponse(
        Block(uncleHeader, BlockBody(Nil, Nil)),
        weight,
        pendingBlock = false,
        emitTotalDifficulty = emitTotalDifficulty
      )
    }
    cutoffFirstByHash(blockHash).map(_ => UncleByBlockHashAndIndexResponse(uncleBlockResponseOpt))
  }

  /** Implements the eth_getUncleByBlockNumberAndIndex method that fetches an uncle from a certain index in a requested
    * block.
    *
    * @param request
    *   with the number/tag of the block and the index of the uncle requested
    * @return
    *   the uncle that the block has at the given index or None if the client doesn't have the block or if there's no
    *   uncle in that index
    */
  def getUncleByBlockNumberAndIndex(
      request: UncleByBlockNumberAndIndexRequest
  ): ServiceResponse[UncleByBlockNumberAndIndexResponse] = IO {
    val UncleByBlockNumberAndIndexRequest(blockParam, uncleIndex) = request
    lazy val uncleBlockResponseOpt = resolveBlock(blockParam).toOption
      .flatMap { case ResolvedBlock(block, pending) =>
        if uncleIndex >= 0 && uncleIndex < block.body.uncleNodesList.size then
          val uncleHeader = block.body.uncleNodesList.apply(uncleIndex.toInt)
          val weight = blockchainReader.getChainWeightByHash(uncleHeader.hash)

          // The block in the response will not have any txs or uncles
          Some(
            BlockResponse(
              Block(uncleHeader, BlockBody(Nil, Nil)),
              weight,
              pendingBlock = pending.isDefined,
              emitTotalDifficulty = emitTotalDifficulty
            )
          )
        else None
      }

    cutoffFirst(blockParam).map(_ => UncleByBlockNumberAndIndexResponse(uncleBlockResponseOpt))
  }

  def getUncleCountByBlockNumber(
      req: GetUncleCountByBlockNumberRequest
  ): ServiceResponse[GetUncleCountByBlockNumberResponse] =
    IO {
      cutoffFirst(req.block).flatMap { _ =>
        resolveBlock(req.block).map { case ResolvedBlock(block, _) =>
          GetUncleCountByBlockNumberResponse(block.body.uncleNodesList.size)
        }
      }
    }

  def getUncleCountByBlockHash(
      req: GetUncleCountByBlockHashRequest
  ): ServiceResponse[GetUncleCountByBlockHashResponse] =
    IO {
      cutoffFirstByHash(req.blockHash).flatMap { _ =>
        blockchainReader.getBlockBodyByHash(BlockHash(req.blockHash)) match
          case Some(blockBody) =>
            Right(GetUncleCountByBlockHashResponse(blockBody.uncleNodesList.size))
          case None =>
            Left(
              JsonRpcError.InvalidParams(s"Block with hash ${Hex.toHexString(req.blockHash.toArray[Byte])} not found")
            )
      }
    }

  def getBlockReceipts(req: GetBlockReceiptsRequest): ServiceResponse[GetBlockReceiptsResponse] = IO {
    lazy val result = resolveBlock(req.block).toOption.flatMap { case ResolvedBlock(block, _) =>
      blockchainReader.getReceiptsByHash(block.header.hash).map { receipts =>
        var baseLogIndex = 0
        block.body.transactionList.zip(receipts).zipWithIndex.map { case ((stx, receipt), idx) =>
          val gasUsed =
            if idx == 0 then receipt.cumulativeGasUsed
            else receipt.cumulativeGasUsed - receipts(idx - 1).cumulativeGasUsed
          val sender = SignedTransaction.getSender(stx).getOrElse(Address(0))
          val resp = TransactionReceiptResponse(receipt, stx, sender, idx, block.header, gasUsed, baseLogIndex)
          baseLogIndex += receipt.logs.size
          resp
        }
      }
    }
    cutoffFirst(req.block).map(_ => GetBlockReceiptsResponse(result))
  }

  /** The pending block `eth_feeHistory(.., "pending")` ends at (B-645): the source's block, when it is built on the
    * head now (the next block of the head, on its hash). One the head has moved from is not the pending block of this
    * head, and is not used: the history then ends at the head, as it does for no block at all.
    */
  private def pendingOnTheHead(): Option[PendingBlockAndState] =
    pendingSource.pending().filter { built =>
      val header = built.pendingBlock.block.header
      blockchainReader.getBestBlockHeader.exists(best =>
        header.number.value == best.number.value + 1 && header.parentHash == best.hash
      )
    }

  /** The base fee of the block after `header`, as go-ethereum's `processBlock` takes it (`CalcBaseFee` when that block
    * is past the activation, else 0): `eth_baseFee`'s rule, which gives 0 on an ETC chain before Olympia.
    */
  private def nextBaseFee(header: BlockHeader): BigInt =
    if header.number.value + 1 >= blockchainConfig.forkBlockNumbers.olympiaBlockNumber then
      com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator.calcBaseFee(header, blockchainConfig)
    else BigInt(0)

  /** The blob base fee of `header`'s own block: its excess blob gas priced at its timestamp, 0 for a header with none
    * (before Cancun, and on ETC).
    */
  private def blobFeeOf(header: BlockHeader): BigInt =
    header.excessBlobGas.fold(BigInt(0))(excess =>
      BlobGasUtils.getBlobGasPrice(excess, header.unixTimestamp, blockchainConfig)
    )

  /** The blob base fee of the block after `header`, as go-ethereum's `processBlock` takes it: the excess blob gas that
    * block would carry (`CalcExcessBlobGas(config, header, header.Time)`: the blob parameters, and the EIP-7918 rule
    * from Osaka, read at the header's own time), priced at that time too. 0 for a header with no excess blob gas.
    */
  private def nextBlobBaseFee(header: BlockHeader): BigInt =
    header.excessBlobGas.fold(BigInt(0)) { excess =>
      val next = BlobGasUtils.expectedExcessBlobGas(
        excess,
        header.blobGasUsed.getOrElse(BigInt(0)),
        header.baseFee.getOrElse(BigInt(0)),
        header.unixTimestamp,
        blockchainConfig
      )
      BlobGasUtils.getBlobGasPrice(next, header.unixTimestamp, blockchainConfig)
    }

  /** `eth_feeHistory`. With `"pending"` as the newest block the history ends at the pending block, with its receipts
    * (its gas used ratio, the rewards of its transactions, its base fee and the next block's), when the source has one
    * built on the head; with none it ends at the head with one block fewer, as core-geth's `resolveBlockRange` does
    * (`blocks--`, "pending block not supported by backend, process only until latest block"). B-645.
    *
    * `baseFeePerGas` and `baseFeePerBlobGas` have one entry more than the blocks answered: the fees of the block after
    * the newest, worked out from its header when no header of that block is stored, as go-ethereum does (B-667).
    */
  def feeHistory(req: FeeHistoryRequest): ServiceResponse[FeeHistoryResponse] = IO {
    val bestBlock = blockchainReader.getBestBlockNumber
    // go-ethereum `Oracle.FeeHistory`: at most MaxHeaderHistory blocks, MaxBlockHistory when rewards are requested
    val maxHistory =
      if req.rewardPercentiles.exists(_.nonEmpty) then gasPriceOracle.config.maxBlockHistory
      else gasPriceOracle.config.maxHeaderHistory
    val requested = req.blockCount.min(maxHistory).toInt
    val atPending = req.newestBlock == BlockParam.Pending
    val pending: Option[PendingBlockAndState] = if atPending then pendingOnTheHead() else None
    val count = if atPending && pending.isEmpty then requested - 1 else requested
    val newestBlockNum = pending match
      case Some(built) => built.pendingBlock.block.header.number.value
      case None =>
        val newestTag = if atPending then BlockParam.Latest else req.newestBlock
        resolveHeader(newestTag).toOption.map(_.header.number.value).getOrElse(bestBlock)
    val oldestBlock = (newestBlockNum - count + 1).max(0)
    // With reward percentiles every block's body and receipts are read: a range from below the history cutoff is
    // refused with 4444, as go-ethereum's block lookup answers (spec 018 C9 d7). Without them, headers only.
    val rewardsBelowTheCutoff =
      req.rewardPercentiles.exists(_.nonEmpty) && count > 0 && oldestBlock < historyCutoff

    // The pending block is no block of the chain: its header, body and receipts are the source's, and the base fee of
    // the block after it is worked out, as no stored header gives it.
    val pendingHeader: Option[BlockHeader] = pending.map(_.pendingBlock.block.header)
    def headerAt(num: Long): Option[BlockHeader] =
      pendingHeader.filter(_.number.value == BigInt(num)).orElse(blockchainReader.getBlockHeaderByNumber(num))
    def blockAndReceiptsOf(header: BlockHeader): Option[(Block, Option[Seq[Receipt]])] =
      pending match
        case Some(built) if built.pendingBlock.block.header.number.value == header.number.value =>
          Some((built.pendingBlock.block, Some(built.pendingBlock.receipts)))
        case _ =>
          blockchainReader
            .getBlockByHash(header.hash)
            .map(block => (block, blockchainReader.getReceiptsByHash(header.hash)))

    // The history has one entry past its newest block: the fees of the block after it (B-667, B-645), always worked out
    // from the newest header as go-ethereum does (`processBlock`: CalcBaseFee, and the blob fee of the excess that block
    // would carry, at the newest header's own time), whether or not that block is stored: its stored blob fee may be
    // priced by a fork's new parameters, which the newest header's rules do not know (beacon review).
    val afterNewest: Long = (newestBlockNum + 1).toLong
    val newestHeader: Option[BlockHeader] = headerAt(newestBlockNum.toLong)
    def worksOutAfterNewest(num: Long): Boolean = num == afterNewest

    val baseFees = (oldestBlock.toLong to afterNewest).map { num =>
      if worksOutAfterNewest(num) then newestHeader.fold(BigInt(0))(nextBaseFee)
      else headerAt(num).flatMap(_.baseFee).getOrElse(BigInt(0))
    }.toSeq

    val gasUsedRatios = (oldestBlock.toLong to newestBlockNum.toLong).map { num =>
      headerAt(num)
        .map { h =>
          if h.gasLimit > GasAmount.Zero then h.gasUsed.value.toDouble / h.gasLimit.value.toDouble else 0.0
        }
        .getOrElse(0.0)
    }.toSeq

    val blobBaseFees = (oldestBlock.toLong to afterNewest).map { num =>
      if worksOutAfterNewest(num) then newestHeader.fold(BigInt(0))(nextBlobBaseFee)
      else headerAt(num).fold(BigInt(0))(blobFeeOf)
    }.toSeq

    val blobGasUsedRatios = (oldestBlock.toLong to newestBlockNum.toLong).map { num =>
      headerAt(num)
        .map { h =>
          h.blobGasUsed
            .map { used =>
              val max = com.chipprbots.ethereum.consensus.engine.BlobGasUtils
                .maxBlobGasPerBlock(h.unixTimestamp, blockchainConfig)
              if used > 0 && max > 0 then used.toDouble / max.toDouble else 0.0
            }
            .getOrElse(0.0)
        }
        .getOrElse(0.0)
    }.toSeq

    // Rewards need the body and the receipts. As in geth's `Oracle.FeeHistory`, the history is cut short at the first
    // block that cannot be fetched (a header-only block below a SNAP pivot, or one past the head): the blocks before
    // it are answered, the rest dropped from every field, and no error is raised.
    val rewardsPrefix: Option[List[Seq[BigInt]]] = req.rewardPercentiles.map { percentiles =>
      (oldestBlock.toLong to newestBlockNum.toLong).iterator
        .map { num =>
          for
            header <- headerAt(num)
            blockAndReceipts <- blockAndReceiptsOf(header)
          yield
            val (block, receiptsOpt) = blockAndReceipts
            val txTipsAndGas: Seq[(BigInt, BigInt)] = receiptsOpt
              .map { receipts =>
                val cumulative = receipts.map(_.cumulativeGasUsed)
                val perTxGas = cumulative.zip(BigInt(0) +: cumulative).map((cum, prev) => cum - prev)
                val baseFee = header.baseFee.getOrElse(BigInt(0))
                block.body.transactionList.zip(perTxGas).map { case (stx, gas) =>
                  val tip = (Transaction.effectiveGasPrice(stx.tx, header.baseFee) - baseFee).max(0)
                  (tip, gas)
                }
              }
              .getOrElse(Seq.empty)
            percentileRewards(txTipsAndGas, header.gasUsed.value, percentiles)
        }
        .takeWhile(_.isDefined)
        .flatten
        .toList
    }
    val returned: Int = rewardsPrefix.fold(gasUsedRatios.size)(_.size)

    if count < 1 then
      // go-ethereum `FeeHistory`: no block to answer for (a count of 0, or the one block of a count of 1 that "pending"
      // gives up for want of a pending block) is oldest block 0 and nothing else, not an error
      Right(FeeHistoryResponse(BigInt(0), Seq.empty, Seq.empty, None, Seq.empty, Seq.empty))
    else if rewardsBelowTheCutoff then Left(JsonRpcError.PrunedHistory)
    else
      Right(
        FeeHistoryResponse(
          oldestBlock = oldestBlock,
          baseFeePerGas = if returned == 0 then Seq.empty else baseFees.take(returned + 1),
          gasUsedRatio = gasUsedRatios.take(returned),
          reward = rewardsPrefix,
          baseFeePerBlobGas = if returned == 0 then Seq.empty else blobBaseFees.take(returned + 1),
          blobGasUsedRatio = blobGasUsedRatios.take(returned)
        )
      )
  }

  def maxPriorityFeePerGas(@unused req: MaxPriorityFeePerGasRequest): ServiceResponse[MaxPriorityFeePerGasResponse] =
    // go-ethereum / core-geth `EthereumAPI.MaxPriorityFeePerGas`: the oracle's suggested tip, on every chain. Where
    // no base fee exists yet (ETC/Mordor before Olympia) every sampled tip is a whole gas price, so this equals
    // eth_gasPrice, as core-geth answers there.
    IO(Right(MaxPriorityFeePerGasResponse(gasPriceOracle.suggestTipCap())))

  def blobBaseFee(@unused req: BlobBaseFeeRequest): ServiceResponse[BlobBaseFeeResponse] = IO {
    val fee = blockchainReader.getBestBlock
      .flatMap(b => b.header.excessBlobGas.map(eg => (eg, b.header.unixTimestamp)))
      .map { case (eg, ts) =>
        com.chipprbots.ethereum.consensus.engine.BlobGasUtils.getBlobGasPrice(eg, ts, blockchainConfig)
      }
      .getOrElse(BigInt(0))
    Right(BlobBaseFeeResponse(fee))
  }

  /** eth_baseFee — the EIP-1559 base fee per gas of the *next* block (the child of current head).
    *
    * Reuses [[com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator.calcBaseFee]] — the same function used by
    * block production and header validation — rather than re-deriving the formula. Gated on whether the next block
    * number has actually crossed the Olympia activation: `calcBaseFee` alone would return the 1 gwei `InitialBaseFee`
    * floor even for a chain that hasn't activated base fees yet, which would be a fabricated answer here. When the next
    * block wouldn't carry a base fee, report `0` — consistent with the `getOrElse(BigInt(0))` fallback already used in
    * [[feeHistory]].
    */
  def baseFee(@unused req: BaseFeeRequest): ServiceResponse[BaseFeeResponse] = IO {
    val fee = blockchainReader.getBestBlock
      .map { parent =>
        val nextBlockNumber = parent.header.number.value + 1
        if nextBlockNumber >= blockchainConfig.forkBlockNumbers.olympiaBlockNumber then
          com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator.calcBaseFee(parent.header, blockchainConfig)
        else BigInt(0)
      }
      .getOrElse(BigInt(0))
    Right(BaseFeeResponse(fee))
  }

  /** eth_capabilities — the node's effective data-retention capabilities, for RPC-router routing decisions.
    *
    * Reports honestly from actual node configuration:
    *   - `state` / `stateproofs` are backed by the state trie, which is subject to this node's [[pruningMode]]. Under
    *     archive pruning, both are fully retained (`oldestBlock = 0`, no delete strategy). Under basic/in-memory
    *     pruning, both report a sliding window of `history` blocks.
    *   - `tx` / `logs` / `receipts` / `blocks` are not pruned by any mechanism in this node's storage layer (no
    *     `PruneSupport` implementation trims block bodies, receipts, or transaction/log indices) — they are always
    *     reported as fully retained.
    */
  def capabilities(@unused req: CapabilitiesRequest): ServiceResponse[CapabilitiesResponse] = IO {
    import com.chipprbots.ethereum.db.storage.pruning.PruningMode

    val bestBlock = blockchainReader.getBestBlock
    val headNumber = bestBlock.map(_.header.number.value).getOrElse(BigInt(0))
    val headHash = bestBlock.map(_.header.hash.value).getOrElse(ByteString(new Array[Byte](32)))

    val stateCapability = pruningMode match
      case PruningMode.ArchivePruning =>
        CapabilitiesResource(disabled = false, oldestBlock = BigInt(0), deleteStrategy = None)
      case PruningMode.BasicPruning(history) =>
        CapabilitiesResource(
          disabled = false,
          oldestBlock = (headNumber - history).max(0),
          deleteStrategy = Some(BigInt(history))
        )
      case PruningMode.InMemoryPruning(history) =>
        CapabilitiesResource(
          disabled = false,
          oldestBlock = (headNumber - history).max(0),
          deleteStrategy = Some(BigInt(history))
        )

    // With a history cutoff recorded, the history kept starts at max(cutoff, L) (spec 018 C9 d7, Cd-C8), so a router
    // sends no query into the cutoff or the gap. With none recorded the answer is today's 0 (`none` is inert, d11).
    val range = blockchainReader.historyRange.current
    val historyOldest = if range.cutoff > 0 then range.earliest else BigInt(0)
    val unprunedCapability =
      CapabilitiesResource(disabled = false, oldestBlock = historyOldest, deleteStrategy = None)

    // The transaction-index window (spec 018 C9 d10, as go-ethereum's `buildCapabilities`): `tx` is a window of the last W
    // blocks, `max(that, head + 1 - W)`, and receipts, which a lookup by transaction hash reaches through the index, are
    // bounded by it too. With W = 0, the default, both are the unpruned answer.
    val window = blockchainReader.txIndexWindow
    val txCapability =
      if window == 0 then unprunedCapability
      else
        CapabilitiesResource(
          disabled = false,
          oldestBlock =
            if headNumber + 1 <= window then historyOldest else (headNumber + 1 - window).max(historyOldest),
          deleteStrategy = Some(window)
        )
    val receiptsCapability = unprunedCapability.copy(oldestBlock = historyOldest.max(txCapability.oldestBlock))

    Right(
      CapabilitiesResponse(
        headNumber = headNumber,
        headHash = headHash,
        state = stateCapability,
        tx = txCapability,
        logs = unprunedCapability,
        receipts = receiptsCapability,
        blocks = unprunedCapability,
        stateproofs = stateCapability
      )
    )
  }

  def getRawBlock(req: GetRawBlockRequest): ServiceResponse[GetRawBlockResponse] = IO {
    lazy val raw = resolveBlock(req.block).toOption.map { case ResolvedBlock(block, _) =>
      ByteString(rlp.encode(block.toRLPEncodable))
    }
    cutoffFirst(req.block).map(_ => GetRawBlockResponse(raw))
  }

  def getRawHeader(req: GetRawHeaderRequest): ServiceResponse[GetRawHeaderResponse] = IO {
    val raw = resolveHeader(req.block).toOption.map { case ResolvedHeader(header, _) =>
      ByteString(rlp.encode(header.toRLPEncodable))
    }
    Right(GetRawHeaderResponse(raw))
  }

  def getRawReceipts(req: GetRawReceiptsRequest): ServiceResponse[GetRawReceiptsResponse] = IO {
    import com.chipprbots.ethereum.blockchain.sync.codec.ReceiptCodecs.*
    lazy val raw = resolveBlock(req.block).toOption.flatMap { case ResolvedBlock(block, _) =>
      blockchainReader.getReceiptsByHash(block.header.hash).map { receipts =>
        receipts.map(r => ByteString(r.toBytes))
      }
    }
    cutoffFirst(req.block).map(_ => GetRawReceiptsResponse(raw))
  }
