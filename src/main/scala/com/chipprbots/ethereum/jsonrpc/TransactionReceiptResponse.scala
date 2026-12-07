package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.FilterManager.TxLog
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPImplicitConversions.*
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.UInt256RLPImplicits.*

/** Params docs copied from - https://eth.wiki/json-rpc/API
  *
  * @param transactionHash
  *   DATA, 32 Bytes - hash of the transaction.
  * @param transactionIndex
  *   QUANTITY - integer of the transactions index position in the block.
  * @param blockHash
  *   DATA, 32 Bytes - hash of the block where this transaction was in.
  * @param blockNumber
  *   QUANTITY - block number where this transaction was in.
  * @param from
  *   DATA, 20 Bytes - address of the sender.
  * @param to
  *   DATA, 20 Bytes - address of the receiver. None when its a contract creation transaction.
  * @param cumulativeGasUsed
  *   QUANTITY - The total amount of gas used when this transaction was executed in the block.
  * @param gasUsed
  *   QUANTITY - The amount of gas used by this specific transaction alone.
  * @param contractAddress
  *   DATA, 20 Bytes - The contract address created, if the transaction was a contract creation, otherwise None.
  * @param logs
  *   Array - Array of log objects, which this transaction generated.
  * @param logsBloom
  *   DATA, 256 Bytes - Bloom filter for light clients to quickly retrieve related logs.
  * @param root
  *   DATA 32 bytes of post-transaction stateroot (pre Byzantium, otherwise None)
  * @param status
  *   QUANTITY either 1 (success) or 0 (failure) (post Byzantium, otherwise None)
  */
case class TransactionReceiptResponse(
    transactionHash: ByteString,
    transactionIndex: BigInt,
    blockNumber: BigInt,
    blockHash: ByteString,
    from: Address,
    to: Option[Address],
    cumulativeGasUsed: BigInt,
    gasUsed: BigInt,
    contractAddress: Option[Address],
    logs: Seq[TxLog],
    logsBloom: ByteString,
    root: Option[ByteString],
    status: Option[BigInt],
    `type`: Option[BigInt] = None,
    effectiveGasPrice: Option[BigInt] = None,
    blobGasUsed: Option[BigInt] = None,
    blobGasPrice: Option[BigInt] = None,
    blockTimestamp: Option[BigInt] = None,
    // EIP-8141 frame transaction (type 0x06) only: who paid, and each frame's result.
    payer: Option[Address] = None,
    frameReceipts: Option[Seq[FrameReceiptResponse]] = None
)

/** One frame's result in a type-0x06 receipt, as `FrameReceipt` carries it. */
final case class FrameReceiptResponse(
    status: BigInt,
    executionGasUsed: BigInt,
    stateGasUsed: BigInt,
    logs: Seq[TxLog]
)

object TransactionReceiptResponse:

  def apply(
      receipt: Receipt,
      stx: SignedTransaction,
      signedTransactionSender: Address,
      transactionIndex: Int,
      blockHeader: BlockHeader,
      gasUsedByTransaction: BigInt,
      baseLogIndex: Int
  )(implicit blockchainConfig: com.chipprbots.ethereum.utils.BlockchainConfig): TransactionReceiptResponse =
    val contractAddress = if stx.tx.isContractInit then
      // do not subtract 1 from nonce because in transaction we have nonce of account before transaction execution
      val hash = kec256(
        rlp.encode(RLPList(toEncodeable(signedTransactionSender.bytes), UInt256(stx.tx.nonce).toRLPEncodable))
      )
      Some(Address(hash))
    else None
    val txLogs = receipt.logs.zipWithIndex.map { case (txLog, index) =>
      TxLog(
        logIndex = baseLogIndex + index,
        transactionIndex = transactionIndex,
        transactionHash = stx.hash.value,
        blockHash = blockHeader.hash.value,
        blockNumber = blockHeader.number.value,
        address = txLog.loggerAddress,
        data = txLog.data,
        topics = txLog.logTopics,
        // uint64 bit pattern -> unsigned BigInt; see BlockResponse.scala for the sign-extension bug this avoids.
        blockTimestamp = Some(blockHeader.unixTimestamp.toUnsignedBigInt)
      )
    }

    val (root, status) = receipt.postTransactionStateHash match
      case FailureOutcome         => (None, Some(BigInt(0)))
      case SuccessOutcome         => (None, Some(BigInt(1)))
      case HashOutcome(stateHash) => (Some(stateHash), None)

    val txType: BigInt = stx.tx match
      case _: LegacyTransaction         => BigInt(0)
      case _: TransactionWithAccessList => BigInt(1)
      case _: TransactionWithDynamicFee => BigInt(2)
      case _: BlobTransaction           => BigInt(3)
      case _: SetCodeTransaction        => BigInt(4)
      case _: FrameTransaction          => BigInt(6)

    // A frame transaction's GASPRICE (EIP-8141) depends on the block's blob base fee when it carries blobs.
    val effectiveGasPrice = Transaction.effectiveGasPrice(
      stx.tx,
      blockHeader.baseFee,
      com.chipprbots.ethereum.consensus.engine.BlobGasUtils.blobBaseFeeOf(blockHeader, blockchainConfig)
    )

    val blobGasUsed: Option[BigInt] = stx.tx match
      case blob: BlobTransaction => Some(BigInt(blob.blobVersionedHashes.size) * BigInt(131072))
      // EIP-8141: a frame transaction carrying blob versioned hashes reports blob gas, as type 3 does.
      case ft: FrameTransaction if ft.blobVersionedHashes.nonEmpty => Some(FrameTransaction.blobGas(ft))
      case _                                                       => None

    // Frame logs get the same block-wide log indexes as the flat `logs` (frames' logs concatenated in frame order).
    val frameReceipts: Option[Seq[FrameReceiptResponse]] = receipt match
      case fr: FrameTxReceipt =>
        val offsets = fr.frames.scanLeft(0)(_ + _.logs.size)
        Some(fr.frames.zipWithIndex.map { case (f, i) =>
          FrameReceiptResponse(
            status = BigInt(f.status),
            executionGasUsed = f.executionGasUsed,
            stateGasUsed = f.stateGasUsed,
            logs = txLogs.slice(offsets(i), offsets(i + 1))
          )
        })
      case _ => None

    val payer: Option[Address] = receipt match
      case fr: FrameTxReceipt => Some(fr.payer)
      case _                  => None

    new TransactionReceiptResponse(
      transactionHash = stx.hash.value,
      transactionIndex = transactionIndex,
      blockNumber = blockHeader.number.value,
      blockHash = blockHeader.hash.value,
      from = signedTransactionSender,
      to = stx.tx.receivingAddress,
      cumulativeGasUsed = receipt.cumulativeGasUsed,
      gasUsed = gasUsedByTransaction,
      contractAddress = contractAddress,
      logs = txLogs,
      logsBloom = receipt.logsBloomFilter.value,
      root = root,
      status = status,
      `type` = Some(txType),
      effectiveGasPrice = Some(effectiveGasPrice),
      blobGasUsed = blobGasUsed,
      // blobGasPrice only for blob (type 3) transactions — fake_exponential of excessBlobGas
      blobGasPrice = blobGasUsed.flatMap(_ =>
        blockHeader.excessBlobGas.map(eg =>
          com.chipprbots.ethereum.consensus.engine.BlobGasUtils
            .getBlobGasPrice(eg, blockHeader.unixTimestamp, blockchainConfig)
        )
      ),
      // uint64 bit pattern -> unsigned BigInt; see BlockResponse.scala for the sign-extension bug this avoids.
      blockTimestamp = Some(blockHeader.unixTimestamp.toUnsignedBigInt),
      payer = payer,
      frameReceipts = frameReceipts
    )
