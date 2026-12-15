package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.mpt.ByteArraySerializable

sealed trait Receipt:
  def postTransactionStateHash: TransactionOutcome
  def cumulativeGasUsed: BigInt
  def logsBloomFilter: BloomFilter
  def logs: Seq[TxLogEntry]

// shared structure for EIP-2930, EIP-1559
abstract class TypedLegacyReceipt(@annotation.unused _transactionTypeId: Byte, val delegateReceipt: LegacyReceipt)
    extends Receipt:
  def postTransactionStateHash: TransactionOutcome = delegateReceipt.postTransactionStateHash
  def cumulativeGasUsed: BigInt = delegateReceipt.cumulativeGasUsed
  def logsBloomFilter: BloomFilter = delegateReceipt.logsBloomFilter
  def logs: Seq[TxLogEntry] = delegateReceipt.logs

object Receipt:

  val byteArraySerializable: ByteArraySerializable[Receipt] = new ByteArraySerializable[Receipt]:

    import com.chipprbots.ethereum.blockchain.sync.codec.ReceiptCodecs.*

    override def fromBytes(bytes: Array[Byte]): Receipt = bytes.toReceipt

    override def toBytes(input: Receipt): Array[Byte] = input.toBytes

object LegacyReceipt:
  def withHashOutcome(
      postTransactionStateHash: ByteString,
      cumulativeGasUsed: BigInt,
      logsBloomFilter: BloomFilter,
      logs: Seq[TxLogEntry]
  ): LegacyReceipt =
    LegacyReceipt(HashOutcome(postTransactionStateHash), cumulativeGasUsed, logsBloomFilter, logs)

object Type01Receipt:
  def withHashOutcome(
      postTransactionStateHash: ByteString,
      cumulativeGasUsed: BigInt,
      logsBloomFilter: BloomFilter,
      logs: Seq[TxLogEntry]
  ): Type01Receipt =
    Type01Receipt(LegacyReceipt.withHashOutcome(postTransactionStateHash, cumulativeGasUsed, logsBloomFilter, logs))

/** @param postTransactionStateHash
  *   For blocks where block.number >= byzantium-block-number (from config), the intermediate state root is replaced by
  *   a status code, 0 indicating failure [[FailureOutcome]] (due to any operation that can cause the transaction or
  *   top-level call to revert) 1 indicating success [[SuccessOutcome]]. For other blocks state root stays
  *   [[HashOutcome]].
  *
  * More description: https://github.com/ethereum/EIPs/blob/master/EIPS/eip-658.md
  */
case class LegacyReceipt(
    postTransactionStateHash: TransactionOutcome,
    cumulativeGasUsed: BigInt,
    logsBloomFilter: BloomFilter,
    logs: Seq[TxLogEntry]
) extends Receipt:
  def toPrettyString(prefix: String): String =
    val stateHash = postTransactionStateHash match
      case HashOutcome(hash) => hash.toArray[Byte]
      case SuccessOutcome    => Array(1.toByte)
      case _                 => Array(0.toByte)

    s"${prefix}{ " +
      s"postTransactionStateHash: ${Hex.toHexString(stateHash)}, " +
      s"cumulativeGasUsed: $cumulativeGasUsed, " +
      s"logsBloomFilter: ${Hex.toHexString(logsBloomFilter.toArray)}, " +
      s"logs: $logs" +
      s"}"

  override def toString: String = toPrettyString("LegacyReceipt")

/** EIP-2930 receipt for Transaction type 1
  * @param legacyReceipt
  */
case class Type01Receipt(legacyReceipt: LegacyReceipt) extends TypedLegacyReceipt(Transaction.Type01, legacyReceipt):
  override def toString: String = legacyReceipt.toPrettyString("Type01Receipt")

object Type02Receipt:
  def withHashOutcome(
      postTransactionStateHash: ByteString,
      cumulativeGasUsed: BigInt,
      logsBloomFilter: BloomFilter,
      logs: Seq[TxLogEntry]
  ): Type02Receipt =
    Type02Receipt(LegacyReceipt.withHashOutcome(postTransactionStateHash, cumulativeGasUsed, logsBloomFilter, logs))

/** EIP-1559 receipt for Transaction type 2 */
case class Type02Receipt(legacyReceipt: LegacyReceipt) extends TypedLegacyReceipt(Transaction.Type02, legacyReceipt):
  override def toString: String = legacyReceipt.toPrettyString("Type02Receipt")

/** EIP-4844 receipt for Transaction type 3 (blob) */
case class Type03Receipt(legacyReceipt: LegacyReceipt) extends TypedLegacyReceipt(Transaction.Type03, legacyReceipt):
  override def toString: String = legacyReceipt.toPrettyString("Type03Receipt")

/** EIP-7702 receipt for Transaction type 4 */
case class Type04Receipt(legacyReceipt: LegacyReceipt) extends TypedLegacyReceipt(Transaction.Type04, legacyReceipt):
  override def toString: String = legacyReceipt.toPrettyString("Type04Receipt")

/** One frame's sub-receipt in an EIP-8141 receipt: `[status, [execution, state], logs]`. `status` is the frame's
  * top-level return code, or [[FrameReceipt.Skipped]] for a frame skipped by a failed atomic batch.
  */
final case class FrameReceipt(status: Int, executionGasUsed: BigInt, stateGasUsed: BigInt, logs: Seq[TxLogEntry])

object FrameReceipt:
  val Failure: Int = 0
  val Success: Int = 1
  val Skipped: Int = 2

/** EIP-8141 receipt for transaction type 6 (pinned at EIPs PR-12714 @ 75fa26cc, "Receipt Encoding"): `0x06 ||
  * rlp([cumulative_gas_used, payer, [frame_receipt, ...]])`.
  *
  * The payload carries no bloom and no transaction-level status. The transaction's logs are its frames' logs
  * concatenated in frame order; the bloom is derived from them for the header's `logsBloom`. The single status that
  * [[Receipt]] (and the RPC) needs is derived too, as the EIP leaves to each interface ("An interface that has to
  * present a single status ... derives it"). Rule (replaced 2026-12-12; the owner's rule of 2026-12-06, "always 1 for
  * an included transaction", is superseded): 1 only if every frame's status is [[FrameReceipt.Success]], else 0. A
  * skipped frame, a failed frame and any status that is not 1 count as failure, and an empty frame list is a success
  * (vacuously). This follows go-ethereum hegota-devnet-0 @ 94a7e8fa `core/types/receipt.go` `FrameTxStatus` and the
  * execution-apis PR-907 @ 8e187368 receipt schema ("derived as 1 if every entry of frameReceipts has status 1,
  * otherwise 0"). The status is for presentation only (JSON-RPC, GraphQL, the console): no encoder, the receipts root,
  * the bloom or the wire reads it for this receipt type, which they encode from `frames`.
  */
final case class FrameTxReceipt(cumulativeGasUsed: BigInt, payer: Address, frames: Vector[FrameReceipt])
    extends Receipt:
  def logs: Seq[TxLogEntry] = frames.flatMap(_.logs)
  lazy val logsBloomFilter: BloomFilter = BloomFilter(com.chipprbots.ethereum.ledger.BloomFilter.create(logs))
  def postTransactionStateHash: TransactionOutcome =
    if frames.forall(_.status == FrameReceipt.Success) then SuccessOutcome else FailureOutcome
