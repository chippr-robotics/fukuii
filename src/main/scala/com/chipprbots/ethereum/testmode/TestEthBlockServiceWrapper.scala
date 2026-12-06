package com.chipprbots.ethereum.testmode

import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.Blockchain
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.jsonrpc.BaseBlockResponse
import com.chipprbots.ethereum.jsonrpc.BlockResponse
import com.chipprbots.ethereum.jsonrpc.EthBlocksService
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.BlockByBlockHashResponse
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.BlockByNumberResponse
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.ServiceResponse
import com.chipprbots.ethereum.ledger.BlockQueue
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteStringUtils.*
import com.chipprbots.ethereum.utils.Logger

/** The eth_getBlockBy* answers of test mode (retesteth). retesteth's `EthGetBlockBy` (ethereum/retesteth develop,
  * `testStructures/types/RPC/EthGetBlockBy.cpp`) requires `totalDifficulty`, which the ETH-family read path omits
  * (execution-apis dropped it), and test mode runs an ETH-family chain (B-707). So these answers are the standard
  * [[com.chipprbots.ethereum.jsonrpc.BlockResponse]], encoded by the standard encoder, with `totalDifficulty` always
  * emitted: every header field of the block's fork, and full transactions in go-ethereum's shape (B-719).
  *
  * Until B-719 they were a test-mode `EthBlockResponse` with legacy transaction fields only, which the Scala 3 block
  * encoder could not encode at all (`Unknown BaseBlockResponse type`), so every test-mode block read failed.
  */
class TestEthBlockServiceWrapper(
    blockchain: Blockchain,
    blockchainReader: BlockchainReader,
    mining: Mining,
    blockQueue: BlockQueue,
    chainConfig: BlockchainConfig
) extends EthBlocksService(blockchain, blockchainReader, mining, blockQueue, blockchainConfig = chainConfig)
    with Logger:

  /** Implements the eth_getBlockByHash method that fetches a requested block. An unknown hash is an error here, not
    * null: retesteth reads blocks it has just imported.
    *
    * @param request
    *   with the hash of the block requested
    * @return
    *   the block requested, with its total difficulty
    */
  override def getByBlockHash(
      request: EthBlocksService.BlockByBlockHashRequest
  ): ServiceResponse[EthBlocksService.BlockByBlockHashResponse] = super
    .getByBlockHash(request)
    .map(
      _.flatMap {
        case BlockByBlockHashResponse(None) =>
          Left(JsonRpcError.LogicError(s"EthBlockService: unable to find block for hash ${request.blockHash.toHex}"))

        case BlockByBlockHashResponse(Some(baseBlockResponse)) if baseBlockResponse.hash.isEmpty =>
          Left(JsonRpcError.LogicError(s"missing hash for block $baseBlockResponse"))

        case BlockByBlockHashResponse(Some(baseBlockResponse)) =>
          Right(BlockByBlockHashResponse(Some(withTotalDifficulty(baseBlockResponse))))
      }
    )

  /** Implements the eth_getBlockByNumber method that fetches a requested block.
    *
    * @param request
    *   with the block requested (by it's number or by tag)
    * @return
    *   the block requested, with its total difficulty, or None if the client doesn't have the block
    */
  override def getBlockByNumber(
      request: EthBlocksService.BlockByNumberRequest
  ): ServiceResponse[EthBlocksService.BlockByNumberResponse] = super
    .getBlockByNumber(request)
    .map(_.map(response => BlockByNumberResponse(response.blockResponse.map(withTotalDifficulty))))

  /** The block with `totalDifficulty` emitted, whatever the network type, and always a quantity: retesteth reads it as
    * a string and refuses null. A block with no stored chain weight (the pending block) gets its parent's total
    * difficulty plus its own difficulty, as import would store it; with no parent weight either, its own difficulty.
    */
  private def withTotalDifficulty(response: BaseBlockResponse): BaseBlockResponse = response match
    case block: BlockResponse =>
      val td = block.totalDifficulty.getOrElse {
        val parentTd = blockchainReader
          .getChainWeightByHash(BlockHash(block.parentHash))
          .map(_.totalDifficulty.value)
          .getOrElse(BigInt(0))
        parentTd + block.difficulty
      }
      block.copy(totalDifficulty = Some(td), emitTotalDifficulty = true)
    case other => other
