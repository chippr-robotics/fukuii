package com.chipprbots.ethereum.testmode

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.consensus.mining.Mining
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.Blockchain
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.jsonrpc.BaseBlockResponse
import com.chipprbots.ethereum.jsonrpc.BaseTransactionResponse
import com.chipprbots.ethereum.jsonrpc.BlockResponse
import com.chipprbots.ethereum.jsonrpc.EthBlocksService
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.BlockByBlockHashResponse
import com.chipprbots.ethereum.jsonrpc.EthBlocksService.BlockByNumberResponse
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.ServiceResponse
import com.chipprbots.ethereum.jsonrpc.TransactionData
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

  /** The block with `totalDifficulty` emitted, whatever the network type. */
  private def withTotalDifficulty(response: BaseBlockResponse): BaseBlockResponse = response match
    case block: BlockResponse => block.copy(emitTotalDifficulty = true)
    case other                => other

final case class EthTransactionResponse(
    hash: ByteString,
    nonce: BigInt,
    blockHash: Option[ByteString],
    blockNumber: Option[BigInt],
    transactionIndex: Option[BigInt],
    from: Option[ByteString],
    to: Option[ByteString],
    value: BigInt,
    gasPrice: BigInt,
    gas: BigInt,
    input: ByteString,
    r: BigInt,
    s: BigInt,
    v: BigInt
) extends BaseTransactionResponse

object EthTransactionResponse:

  def apply(tx: TransactionData)(using blockchainConfig: BlockchainConfig): EthTransactionResponse =
    EthTransactionResponse(tx.stx, tx.blockHeader, tx.transactionIndex)

  def apply(
      stx: SignedTransaction,
      blockHeader: Option[BlockHeader] = None,
      transactionIndex: Option[Int] = None
  )(using blockchainConfig: BlockchainConfig): EthTransactionResponse =
    EthTransactionResponse(
      hash = stx.hash.value,
      nonce = stx.tx.nonce,
      blockHash = blockHeader.map(_.hash.value),
      blockNumber = blockHeader.map(_.number.value),
      transactionIndex = transactionIndex.map(txIndex => BigInt(txIndex)),
      from = SignedTransaction.getSender(stx).map(_.bytes),
      to = stx.tx.receivingAddress.map(_.bytes),
      value = stx.tx.value,
      gasPrice = stx.tx.gasPrice.value,
      gas = stx.tx.gasLimit.value,
      input = stx.tx.payload,
      r = stx.signature.r,
      s = stx.signature.s,
      v = stx.signature.v
    )
