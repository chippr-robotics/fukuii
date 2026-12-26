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
import com.chipprbots.ethereum.transactions.ForkPoint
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

  object FeeHistoryResponse:
    /** The answer for no block: go-ethereum's `FeeHistory` returns `common.Big0` and nothing else for a block count of
      * 0, a range `resolveBlockRange` gives up (`blocks == 0`), and one whose first block cannot be fetched
      * (`firstMissing == 0`). The encoder writes it as `{"oldestBlock":"0x0","gasUsedRatio":null}` (B-683).
      */
    val Empty: FeeHistoryResponse = FeeHistoryResponse(BigInt(0), Seq.empty, Seq.empty, None, Seq.empty, Seq.empty)

  /** The most reward percentiles one `eth_feeHistory` may ask for on an ETH chain: go-ethereum's `maxQueryLimit`
    * (`eth/gasprice/feehistory.go`, master). core-geth at 4720ac33 has no such limit, so an ETC chain has none.
    */
  val MaxRewardPercentiles: Int = 100

  /** The reward percentiles of a request, as `Oracle.FeeHistory` checks them (go-ethereum `eth/gasprice/feehistory.go`,
    * the same in core-geth at 4720ac33), after the block count and before the block range:
    *   - more than [[MaxRewardPercentiles]], when `queryLimited` (an ETH chain): `invalid reward percentile: over the
    *     query limit 100` (go-ethereum master only; core-geth has no limit)
    *   - one outside 0 to 100: `invalid reward percentile: %f`
    *   - one not above the one before it: `invalid reward percentile: #%d:%f >= #%d:%f`
    *
    * They are plain errors there, so the RPC layer's default code `-32000`. The first found is the answer, the checks
    * made element by element. An empty list is no request for rewards: `None`, as `len(rewardPercentiles) != 0`.
    */
  def validatedPercentiles(
      requested: Option[Seq[Double]],
      queryLimited: Boolean
  ): Either[JsonRpcError, Option[Seq[Double]]] =
    val wanted: Vector[Double] = requested.getOrElse(Seq.empty).toVector
    def invalid(detail: String): JsonRpcError = JsonRpcError.LogicError(s"invalid reward percentile: $detail")
    def problemAt(i: Int): Option[JsonRpcError] =
      val p = wanted(i)
      if p < 0 || p > 100 then Some(invalid(goFloat(p)))
      else if i > 0 && p <= wanted(i - 1) then
        Some(invalid(s"#${i - 1}:${goFloat(wanted(i - 1))} >= #$i:${goFloat(p)}"))
      else None
    val overTheLimit: Boolean = queryLimited && wanted.size > MaxRewardPercentiles
    val problem: Option[JsonRpcError] =
      if overTheLimit then Some(invalid(s"over the query limit $MaxRewardPercentiles"))
      else wanted.indices.iterator.flatMap(problemAt).nextOption()
    problem.toLeft(Some(wanted).filter(_.nonEmpty))

  /** A float as Go's `fmt` prints it with `%f`: the exact value to 6 decimals, rounded half to even. */
  private def goFloat(d: Double): String =
    if d.isNaN then "NaN"
    else if d.isPosInfinity then "+Inf"
    else if d.isNegInfinity then "-Inf"
    else new java.math.BigDecimal(d).setScale(6, java.math.RoundingMode.HALF_EVEN).toPlainString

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
  object CapabilitiesResource:
    /** A resource this node does not serve at all: on the wire, `{"disabled": true}` and nothing else. */
    val Disabled: CapabilitiesResource = CapabilitiesResource(disabled = true, oldestBlock = 0, deleteStrategy = None)

  /** What the state store says about the lowest block whose state the node serves, for `eth_capabilities`. */
  enum StateFloor:
    /** The store cannot say (the hash layout, and a service built without one): reported from the pruning mode. */
    case Unreported

    /** No state held. On the unified layout: before the first anchor, while a sync is under way, after a clear. On the
      * hash layout: the head's state root is not in the store (B-1222). No state query can be answered, so the resource
      * is reported disabled (B-1217).
      */
    case NothingHeld

    /** `PathStateStorage.oldestStateServed`: a bound, not a promise (spec 040). */
    case From(block: BigInt)

  object StateFloor:
    /** The unified layout's store answers for itself. The hash layout reports no floor, but whether its head's state is
      * there at all is known (`headStateHeld`, read only then): while it is not, as during a sync that has set the head
      * and not finished the state, no state query is answered, and none is advertised (B-1222).
      */
    def of(
        store: Option[com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage],
        headStateHeld: => Boolean
    ): StateFloor =
      store.fold(if headStateHeld then Unreported else NothingHeld)(_.oldestStateServed.fold(NothingHeld)(From(_)))

    /** As the node asks it: the head's state is held when the store answers to its root
      * ([[BlockchainReader.holdsStateOf]]). A node with no head yet is left unreported.
      */
    def of(
        store: Option[com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage],
        reader: BlockchainReader
    ): StateFloor = of(store, headStateHeld = reader.getBestBlockHeader.forall(reader.holdsStateOf))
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
    // Plain (non-`given`) constructor param, injectable by tests — e.g. to exercise the fee-market-activated
    // branch of eth_baseFee without needing a live chain past the fork block. `given` class members are
    // final in Scala 3 and cannot be overridden by subclassing, so this can't be a `given` itself and
    // remain testable — instead it backs an anonymous `given` below for the implicit call sites in this
    // class (TransactionReceiptResponse, SignedTransaction.getSender) that require one in scope.
    val blockchainConfig: BlockchainConfig = Config.blockchains.blockchainConfig,
    // NodeBuilder passes the node's one oracle (shared with EthTxService); tests get their own
    gasPriceOracleOpt: Option[GasPriceOracle] = None,
    // where "pending" comes from (B-624): NodeBuilder passes the node's one source; a test that needs none has none
    val pendingSource: PendingSource = PendingSource.Unavailable,
    // What the state store says of the lowest block whose state this node may serve ([[EthBlocksService.StateFloor]]):
    // unreported where the store cannot say, and `eth_capabilities` then reports from the pruning mode alone.
    stateFloor: () => EthBlocksService.StateFloor = () => EthBlocksService.StateFloor.Unreported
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
    * is past the activation, else 0): `eth_baseFee`'s rule, which gives 0 on an ETC chain before Wasp (and 0 after it,
    * Zero's pinned base fee).
    */
  private def nextBaseFee(header: BlockHeader): BigInt =
    // The next block's timestamp is not known: the pending-block proxy (head.number + 1, head.timestamp), spec 032 D6.
    val next = ForkPoint.pending(header)
    if blockchainConfig.isFeeMarketActive(next.number, next.timestamp) then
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
    *
    * With no block to answer for the response is [[FeeHistoryResponse.Empty]] (B-683), and `reward` is there only when
    * a non-empty list of percentiles was asked for, as in go-ethereum.
    *
    * The checks are go-ethereum's `Oracle.FeeHistory`, in its order: a block count below 1 is the empty answer whatever
    * else was asked; then the percentiles ([[validatedPercentiles]]); then the end of the range ([[feeHistoryEnd]]: a
    * number above the head is an error, as `resolveBlockRange`'s `errRequestBeyondHead`, and a block that a tag or hash
    * names and that is not there is an error, not the head).
    *
    * The blob fields, `baseFeePerBlobGas` and `blobGasUsedRatio`, are there on an ETH chain only: core-geth's
    * `feeHistoryResult` has no such fields (`internal/ethapi/api.go` at 4720ac33), go-ethereum's has both.
    */
  def feeHistory(req: FeeHistoryRequest): ServiceResponse[FeeHistoryResponse] = IO {
    if req.blockCount < 1 then Right(FeeHistoryResponse.Empty)
    else
      for
        percentiles <- validatedPercentiles(req.rewardPercentiles, blockchainConfig.networkType == NetworkType.ETH)
        upTo <- feeHistoryEnd(req.newestBlock)
        response <- feeHistoryOf(req.blockCount, percentiles, upTo)
      yield response
  }

  /** Where the range of an `eth_feeHistory` ends: the newest block, and the pending block when that is the end. */
  private case class FeeHistoryEnd(number: BigInt, pending: Option[PendingBlockAndState], pendingGivenUp: Boolean)

  /** The end of the range `newest` names, as go-ethereum's `resolveBlockRange` resolves it. A number above the head is
    * `-32000 request beyond head block: requested N, head M` (`errRequestBeyondHead`, wrapped with the numbers), the
    * check made before any tag is looked at. A block number above `MaxInt64` is the RPC layer's own `-32602 invalid
    * argument 1: block number larger than int64`. "pending" ends at the pending block when there is one built on the
    * head, else at the head with one block fewer (`blocks--`, B-645). The other tags and a hash name a block, or are an
    * error: `safe block not found`, `finalized block not found` (`HeaderByNumber`), the resolver's own for the rest.
    * This once took the head for any of them, and answered the head's history.
    */
  private def feeHistoryEnd(newest: BlockParam): Either[JsonRpcError, FeeHistoryEnd] =
    val head: BigInt = blockchainReader.getBestBlockNumber
    def headerNumberOf(tag: BlockParam): Either[JsonRpcError, BigInt] =
      resolveHeader(tag).map(_.header.number.value).left.map { notResolved =>
        tag match
          case BlockParam.Safe      => JsonRpcError.LogicError("safe block not found")
          case BlockParam.Finalized => JsonRpcError.LogicError("finalized block not found")
          case _                    => notResolved
      }
    def beyondHead(requested: BigInt): JsonRpcError =
      JsonRpcError.LogicError(s"request beyond head block: requested $requested, head $head")
    newest match
      case BlockParam.WithNumber(n) if n > BigInt(Long.MaxValue) =>
        Left(JsonRpcError.InvalidParams("invalid argument 1: block number larger than int64"))
      case BlockParam.WithNumber(n) if n > head => Left(beyondHead(n))
      case BlockParam.Pending =>
        pendingOnTheHead() match
          case Some(built) =>
            Right(FeeHistoryEnd(built.pendingBlock.block.header.number.value, Some(built), pendingGivenUp = false))
          case None => headerNumberOf(BlockParam.Latest).map(FeeHistoryEnd(_, None, pendingGivenUp = true))
      // a block named by hash may be one of a branch above the head: no more the history's end than a number above it
      case tag =>
        headerNumberOf(tag).flatMap(n =>
          Either.cond(n <= head, FeeHistoryEnd(n, None, pendingGivenUp = false), beyondHead(n))
        )

  /** The history of `blockCount` blocks to `upTo`, once the request is checked: its blocks, rewards and fees. */
  private def feeHistoryOf(
      blockCount: BigInt,
      percentiles: Option[Seq[Double]],
      upTo: FeeHistoryEnd
  ): Either[JsonRpcError, FeeHistoryResponse] =
    // go-ethereum `Oracle.FeeHistory`: at most MaxHeaderHistory blocks, MaxBlockHistory when rewards are requested
    val maxHistory =
      if percentiles.isDefined then gasPriceOracle.config.maxBlockHistory
      else gasPriceOracle.config.maxHeaderHistory
    val requested = blockCount.min(maxHistory).toInt
    val pending: Option[PendingBlockAndState] = upTo.pending
    val count = if upTo.pendingGivenUp then requested - 1 else requested
    val newestBlockNum = upTo.number
    val oldestBlock = (newestBlockNum - count + 1).max(0)
    // With reward percentiles every block's body and receipts are read: a range from below the history cutoff is
    // refused with 4444, as go-ethereum's block lookup answers (spec 018 C9 d7). Without them, headers only.
    val rewardsBelowTheCutoff =
      percentiles.isDefined && count > 0 && oldestBlock < historyCutoff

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

    // The blob fields are go-ethereum's. core-geth's `feeHistoryResult` and `processedFees` have none (api.go and
    // feehistory.go at 4720ac33), and an ETC chain has no blob transactions: there they are left empty, which the
    // encoder leaves out, and an ETH chain answers them as go-ethereum does.
    val blobFields: Boolean = blockchainConfig.networkType == NetworkType.ETH

    val blobBaseFees: Seq[BigInt] =
      if !blobFields then Seq.empty
      else
        (oldestBlock.toLong to afterNewest).map { num =>
          if worksOutAfterNewest(num) then newestHeader.fold(BigInt(0))(nextBlobBaseFee)
          else headerAt(num).fold(BigInt(0))(blobFeeOf)
        }.toSeq

    val blobGasUsedRatios: Seq[Double] =
      if !blobFields then Seq.empty
      else
        (oldestBlock.toLong to newestBlockNum.toLong).map { num =>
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
    val rewardsPrefix: Option[List[Seq[BigInt]]] = percentiles.map { wanted =>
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
                // A blob-carrying frame transaction's price (EIP-8141 GASPRICE) reads the block's blob base fee.
                val blobBaseFee = com.chipprbots.ethereum.consensus.engine.BlobGasUtils
                  .blobBaseFeeOf(header, blockchainConfig)
                block.body.transactionList.zip(perTxGas).map { case (stx, gas) =>
                  val tip = (Transaction.effectiveGasPrice(stx.tx, header.baseFee, blobBaseFee) - baseFee).max(0)
                  (tip, gas)
                }
              }
              .getOrElse(Seq.empty)
            percentileRewards(txTipsAndGas, header.gasUsed.value, wanted)
        }
        .takeWhile(_.isDefined)
        .flatten
        .toList
    }
    val returned: Int = rewardsPrefix.fold(gasUsedRatios.size)(_.size)

    if rewardsBelowTheCutoff then Left(JsonRpcError.PrunedHistory)
    else if count < 1 || returned == 0 then
      // go-ethereum `FeeHistory`: no block to answer for is oldest block 0 and nothing else, not an error, whatever
      // made it so: a count of 0, the one block of a count of 1 that "pending" gives up for want of a pending block
      // (`resolveBlockRange`'s `blocks == 0`), or a first block that cannot be fetched (`firstMissing == 0`). It is
      // not the range's oldest block with empty lists (B-683).
      Right(FeeHistoryResponse.Empty)
    else
      Right(
        FeeHistoryResponse(
          oldestBlock = oldestBlock,
          baseFeePerGas = baseFees.take(returned + 1),
          gasUsedRatio = gasUsedRatios.take(returned),
          reward = rewardsPrefix,
          baseFeePerBlobGas = blobBaseFees.take(returned + 1),
          blobGasUsedRatio = blobGasUsedRatios.take(returned)
        )
      )

  def maxPriorityFeePerGas(@unused req: MaxPriorityFeePerGasRequest): ServiceResponse[MaxPriorityFeePerGasResponse] =
    // go-ethereum / core-geth `EthereumAPI.MaxPriorityFeePerGas`: the oracle's suggested tip, on every chain. Where
    // no base fee exists yet (ETC/Mordor before Wasp) every sampled tip is a whole gas price, so this equals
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
    * number has actually crossed the fee market's activation (London on ETH, Wasp on ETC): `calcBaseFee` alone would
    * return the 1 gwei `InitialBaseFee` floor even for a chain that hasn't activated base fees yet, which would be a
    * fabricated answer here. When the next block wouldn't carry a base fee, report `0` — consistent with the
    * `getOrElse(BigInt(0))` fallback already used in [[feeHistory]].
    */
  def baseFee(@unused req: BaseFeeRequest): ServiceResponse[BaseFeeResponse] = IO {
    val fee = blockchainReader.getBestBlock
      .map { parent =>
        // Pending-block proxy (head.number + 1, head.timestamp), as nextBaseFee.
        val next = ForkPoint.pending(parent.header)
        if blockchainConfig.isFeeMarketActive(next.number, next.timestamp) then
          com.chipprbots.ethereum.consensus.eip1559.BaseFeeCalculator.calcBaseFee(parent.header, blockchainConfig)
        else BigInt(0)
      }
      .getOrElse(BigInt(0))
    Right(BaseFeeResponse(fee))
  }

  /** eth_capabilities — the node's effective data-retention capabilities, for RPC-router routing decisions.
    *
    * Reports honestly from actual node configuration:
    *   - `state` / `stateproofs` are backed by the state trie, which is subject to this node's [[pruningMode]]: no
    *     delete strategy under archive pruning, a sliding window of `history` blocks under basic/in-memory pruning.
    *     Their `oldestBlock` follows what the state store says it serves ([[stateFloor]], spec 040). An archive's state
    *     history begins at the genesis only on a node that executed from it: the block it begins at is reported. A node
    *     without a history reports `head - history`, the least it keeps, or a later block when its records do not lead
    *     that far back yet (after a sync). It is never reported as reaching further than `history`, although its
    *     records often do: the window is what it commits to. Where the store cannot say, the answer is 0 under archive
    *     pruning and `head - history` otherwise. Where the store holds no state at all (the unified layout before its
    *     first anchor, during a sync, after a clear; the hash layout while the head's state root is not in it, as
    *     between a SNAP sync setting the head to its pivot and the pivot's state being there, B-1222), both are
    *     reported disabled: no state query is answered then, whatever the mode would keep (B-1217).
    *   - `tx` / `logs` / `receipts` / `blocks` are not pruned by any mechanism in this node's storage layer (no
    *     `PruneSupport` implementation trims block bodies, receipts, or transaction/log indices) — they are always
    *     reported as fully retained.
    */
  def capabilities(@unused req: CapabilitiesRequest): ServiceResponse[CapabilitiesResponse] = IO {
    import com.chipprbots.ethereum.db.storage.pruning.PruningMode

    val bestBlock = blockchainReader.getBestBlock
    val headNumber = bestBlock.map(_.header.number.value).getOrElse(BigInt(0))
    val headHash = bestBlock.map(_.header.hash.value).getOrElse(ByteString(new Array[Byte](32)))

    // As the store says it, also when that is above the head (a best-block pointer that lags the state): a router
    // that reads `oldestBlock > headNumber` sends nothing here, which is right, since nothing below it is served.
    val floor = stateFloor()
    val stateServedFrom = floor match
      case StateFloor.From(block) => Some(block.max(0))
      case _                      => None
    def slidingState(history: Int): CapabilitiesResource =
      val leastKept = (headNumber - history).max(0)
      CapabilitiesResource(
        disabled = false,
        // no further back than the window that is reported with it, and no further than the records lead
        oldestBlock = stateServedFrom.fold(leastKept)(_.max(leastKept)),
        deleteStrategy = Some(BigInt(history))
      )
    val stateCapability = pruningMode match
      // no state held: no state query is answered, whatever the mode would keep (B-1217)
      case _ if floor == StateFloor.NothingHeld => CapabilitiesResource.Disabled
      case PruningMode.ArchivePruning =>
        CapabilitiesResource(
          disabled = false,
          oldestBlock = stateServedFrom.getOrElse(BigInt(0)),
          deleteStrategy = None
        )
      case PruningMode.BasicPruning(history)    => slidingState(history)
      case PruningMode.InMemoryPruning(history) => slidingState(history)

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

  // The debug_getRaw* methods answer an error for a block they cannot find, as geth's DebugAPI does (`block #N not
  // found`, `header #N not found`, a plain error, so -32000): their result is bytes, which null is not, and null is
  // what they answered before (B-1000). A block named by hash, tag or pending keeps its resolver's error.
  def getRawBlock(req: GetRawBlockRequest): ServiceResponse[GetRawBlockResponse] = IO {
    for
      _ <- cutoffFirst(req.block)
      resolved <- rawNotFound(req.block, "block")(resolveBlock(req.block))
    yield GetRawBlockResponse(Some(ByteString(rlp.encode(resolved.block.toRLPEncodable))))
  }

  def getRawHeader(req: GetRawHeaderRequest): ServiceResponse[GetRawHeaderResponse] = IO {
    rawNotFound(req.block, "header")(resolveHeader(req.block)).map { case ResolvedHeader(header, _) =>
      GetRawHeaderResponse(Some(ByteString(rlp.encode(header.toRLPEncodable))))
    }
  }

  def getRawReceipts(req: GetRawReceiptsRequest): ServiceResponse[GetRawReceiptsResponse] = IO {
    import com.chipprbots.ethereum.blockchain.sync.codec.ReceiptCodecs.*
    for
      _ <- cutoffFirst(req.block)
      resolved <- rawNotFound(req.block, "block")(resolveBlock(req.block))
      receipts <- blockchainReader
        .getReceiptsByHash(resolved.block.header.hash)
        .toRight(JsonRpcError.LogicError(s"receipts of block #${resolved.block.header.number.value} not found"))
    yield GetRawReceiptsResponse(Some(receipts.map(r => ByteString(r.toBytes))))
  }

  private def rawNotFound[A](param: BlockParam, what: String)(
      resolved: Either[JsonRpcError, A]
  ): Either[JsonRpcError, A] =
    param match
      case BlockParam.WithNumber(n) => resolved.left.map(_ => JsonRpcError.LogicError(s"$what #$n not found"))
      case _                        => resolved
