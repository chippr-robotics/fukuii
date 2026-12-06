package com.chipprbots.ethereum.consensus.validators.std

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.consensus.pow.blocks.OmmersSeqEnc
import com.chipprbots.ethereum.consensus.validators.BlockValidator
import com.chipprbots.ethereum.crypto.*
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.domain.Withdrawal
import com.chipprbots.ethereum.domain.Withdrawal.WithdrawalEnc
import com.chipprbots.ethereum.domain.Withdrawal.toWithdrawal
import com.chipprbots.ethereum.mpt.ByteArraySerializable
import com.chipprbots.ethereum.rlp.encode as rlpEncode
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.ByteUtils.or

object StdBlockValidator extends BlockValidator:

  /** EIP-7934 MAX_RLP_BLOCK_SIZE: the cap on an RLP-encoded block, 8 MiB.
    *
    * This is the EIP's own value, not an ETC-specific reduction of it. EIP-7934 defines MAX_BLOCK_SIZE = 10 MiB and
    * SAFETY_MARGIN = 2 MiB, and MAX_RLP_BLOCK_SIZE is their difference -- 10,485,760 - 2,097,152 = 8,388,608. An
    * earlier version of this comment described 8 MiB as ETC adapting Ethereum's "10 MiB cap" down for lower gas limits;
    * that reading is wrong and would mislead anyone tempted to raise it to 10 MiB for ETH. Both chains want exactly
    * this number.
    *
    * Enforced by [[validateBlockRLPSize]] only from ETH's Osaka fork on, at the block's own timestamp. EIP-7934 is
    * scheduled into Osaka by EIP-7607, execution-specs applies it only in `osaka/fork.py` (`state_transition`) and
    * later forks, and go-ethereum's `BlockValidator.ValidateBody` opens with `IsOsaka(number, time) && block.Size() >
    * params.MaxBlockSize`. A pre-Osaka block larger than the cap is valid: EEST tests@v21.0.0
    * `fork_transition_block_rlp_limit` (PragueToOsakaAtTime15k) carries one of 8,388,609 bytes at timestamp 14,999.
    *
    * ETC has no such rule. No ECIP adopts EIP-7934 and core-geth has no block-size cap, so no ETC block is ever
    * rejected for its size, and no ETC chain config declares an Osaka timestamp (ChainConfigMatrixSpec pins that).
    */
  val BlockRLPSizeCap: Long = 8L * 1024 * 1024 // 8,388,608

  /** Validates [[com.chipprbots.ethereum.domain.BlockHeader.transactionsRoot]] matches [[BlockBody.transactionList]]
    * based on validations stated in section 4.4.2 of http://paper.gavwood.com/
    *
    * @param block
    *   Block to validate
    * @return
    *   Block if valid, a Some otherwise
    */
  private def validateTransactionRoot(block: Block): Either[BlockError, BlockValid] =
    val isValid = MptListValidator.isValid[SignedTransaction](
      block.header.transactionsRoot.toArray,
      block.body.transactionList,
      SignedTransaction.byteArraySerializable
    )
    if isValid then Right(BlockValid)
    else Left(BlockTransactionsHashError)

  /** Validates [[BlockBody.uncleNodesList]] against [[com.chipprbots.ethereum.domain.BlockHeader.ommersHash]] based on
    * validations stated in section 4.4.2 of http://paper.gavwood.com/
    *
    * @param block
    *   Block to validate
    * @return
    *   Block if valid, a Some otherwise
    */
  private def validateOmmersHash(block: Block): Either[BlockError, BlockValid] =
    val encodedOmmers: Array[Byte] = block.body.uncleNodesList.toBytes
    if kec256(encodedOmmers).sameElements(block.header.ommersHash.value) then Right(BlockValid)
    else Left(BlockOmmersHashError)

  /** Validates [[Receipt]] against [[com.chipprbots.ethereum.domain.BlockHeader.receiptsRoot]] based on validations
    * stated in section 4.4.2 of http://paper.gavwood.com/
    *
    * @param blockHeader
    *   Block header to validate
    * @param receipts
    *   Receipts to use
    * @return
    */
  private def validateReceipts(blockHeader: BlockHeader, receipts: Seq[Receipt]): Either[BlockError, BlockValid] =

    val isValid =
      MptListValidator.isValid[Receipt](blockHeader.receiptsRoot.toArray, receipts, Receipt.byteArraySerializable)
    if isValid then Right(BlockValid)
    else Left(BlockReceiptsHashError)

  /** Validates [[com.chipprbots.ethereum.domain.BlockHeader.logsBloom]] against [[Receipt.logsBloomFilter]] based on
    * validations stated in section 4.4.2 of http://paper.gavwood.com/
    *
    * @param blockHeader
    *   Block header to validate
    * @param receipts
    *   Receipts to use
    * @return
    */
  private def validateLogBloom(blockHeader: BlockHeader, receipts: Seq[Receipt]): Either[BlockError, BlockValid] =
    val logsBloomOr: BloomFilter =
      if receipts.isEmpty then BloomFilter.Empty
      else BloomFilter(ByteString(or(receipts.map(_.logsBloomFilter.toArray)*)))
    if logsBloomOr == blockHeader.logsBloom then Right(BlockValid)
    else Left(BlockLogBloomError)

  /** EIP-7934, the one place the rule lives: from ETH Osaka on (at the block's own timestamp), a block whose RLP
    * encoding exceeds [[BlockRLPSizeCap]] is invalid. Before Osaka, and on every ETC chain, no size is checked. See
    * [[BlockRLPSizeCap]] for the sources.
    *
    * A consensus rule of the block, so it is not part of [[validateHeaderAndBody]]: that check also answers "does this
    * body belong to this header" for sync and export callers, which must not apply fork rules. Block import reaches it
    * through `validateBlockBeforeExecution` (StdValidators, ValidatorsExecutor), the Engine API through
    * `EngineApiService.newPayload`.
    *
    * `Block.size` is go-ethereum's `block.Size()`: the RLP of [header, transactions, uncles, withdrawals],
    * execution-specs osaka `len(rlp.encode(block))`.
    */
  def validateBlockRLPSize(block: Block)(using blockchainConfig: BlockchainConfig): Either[BlockError, BlockValid] =
    if !blockchainConfig.isOsakaTimestamp(block.header.unixTimestamp) then Right(BlockValid)
    else
      val size = Block.size(block)
      if size <= BlockRLPSizeCap then Right(BlockValid)
      else Left(BlockRLPSizeError(size, BlockRLPSizeCap))

  /** This method allows validate a Block. It only performs the following validations (stated on section 4.4.2 of
    * http://paper.gavwood.com/):
    *   - BlockValidator.validateTransactionRoot
    *   - BlockValidator.validateOmmersHash
    *   - BlockValidator.validateReceipts
    *   - BlockValidator.validateLogBloom
    *
    * @param block
    *   Block to validate
    * @param receipts
    *   Receipts to be in validation process
    * @return
    *   The block if validations are ok, error otherwise
    */
  def validate(block: Block, receipts: Seq[Receipt]): Either[BlockError, BlockValid] =
    for
      _ <- validateHeaderAndBody(block.header, block.body)
      _ <- validateBlockAndReceipts(block.header, receipts)
    yield BlockValid

  /** This method allows validate that a BlockHeader matches a BlockBody.
    *
    * @param blockHeader
    *   to validate
    * @param blockBody
    *   to validate
    * @return
    *   The block if the header matched the body, error otherwise
    */
  def validateHeaderAndBody(blockHeader: BlockHeader, blockBody: BlockBody): Either[BlockError, BlockValid] =
    val block = Block(blockHeader, blockBody)
    for
      _ <- validateTransactionRoot(block)
      _ <- validateOmmersHash(block)
      _ <- validateWithdrawalsPresence(block)
      _ <- validateWithdrawalsRoot(block)
      _ <- validateBlobGasUsed(block)
    yield BlockValid

  /** EIP-4844: the header's blobGasUsed must account for exactly the blobs the body carries, and a header without
    * blobGasUsed (pre-Cancun) must not be followed by a body that carries any. Mirrors go-ethereum
    * `core/block_validator.go` `ValidateBody` ("blob gas used mismatch" / "data blobs present in block body").
    *
    * This is a body-vs-header rule, which is why it lives here and not in the header validator: the header validator
    * checks blobGasUsed against its own bounds (at most the per-block max, a multiple of GAS_PER_BLOB) and checks
    * excessBlobGas against the parent, but it never sees the transactions. Before this check existed the rule ran only
    * inside `EngineApiService.newPayload`, so every path that imports through `validateBlockBeforeExecution` (chain.rlp
    * import, regular sync) accepted a block whose header misstated its blob gas.
    *
    * go-ethereum compares `blobGasUsed / GAS_PER_BLOB` with the blob count; this compares `blobGasUsed` with `blobs *
    * GAS_PER_BLOB`. The two agree on every header that passes header validation (which requires a multiple of
    * GAS_PER_BLOB), and the exact comparison stays strict for the callers that match bodies to headers without header
    * validation (BlockFetcherState, SyncBlocksValidator).
    *
    * ETC: headers never carry blobGasUsed and blocks never carry blob transactions (type 3 is rejected pre-Cancun by
    * the signed-transaction validator), so both arms are inert there.
    */
  private def validateBlobGasUsed(block: Block): Either[BlockError, BlockValid] =
    // Type 3 and, from Bogota, type 6 (EIP-8141 "Blob handling"): Transaction.blobVersionedHashes covers both.
    val blobs = block.body.transactionList.iterator.map(stx => Transaction.blobVersionedHashes(stx.tx).size).sum
    block.header.blobGasUsed match
      case Some(headerBlobGasUsed) =>
        val computed = BigInt(blobs) * BlobGasUtils.GAS_PER_BLOB
        if headerBlobGasUsed == computed then Right(BlockValid)
        else Left(BlockBlobGasUsedError(headerBlobGasUsed, computed))
      case None =>
        if blobs == 0 then Right(BlockValid)
        else Left(BlockBlobsWithoutBlobGasError(blobs))

  /** EIP-4895: pre-Shanghai blocks (header.withdrawalsRoot = None) MUST NOT attach a withdrawals field to the body.
    *
    * Note this rejects `Some(Seq.empty)` as well as `Some(nonEmpty)` — `Block.BlockEnc` serialises `body.withdrawals`
    * by *presence*, so `Some(Seq.empty)` still produces a 4-item block RLP that's structurally a Shanghai-era encoding
    * even though no withdrawals are carried. A pre-Shanghai block must RLP-encode as a 3-item list, which means
    * `body.withdrawals = None`.
    *
    * The reverse case (Shanghai header + no withdrawals field in body) is rejected too. `Block.toBlock` catches it for
    * whole blocks, but a body that never went through that decoder (a `BlockBodies` reply, a body built locally)
    * reaches this check with the field absent.
    */
  private def validateWithdrawalsPresence(block: Block): Either[BlockError, BlockValid] =
    (block.header.withdrawalsRoot, block.body.withdrawals) match
      case (None, Some(_)) => Left(BlockWithdrawalsOrphanedError)
      // go-ethereum core/block_validator.go ValidateBody: "missing withdrawals in block body". A body built or decoded
      // without the field (a 3-item body) passes validateWithdrawalsRoot under the empty root, because an absent list
      // hashes like an empty one, but it is not the block the header names (CQ-020-07).
      case (Some(_), None) => Left(BlockWithdrawalsMissingError)
      case _               => Right(BlockValid)

  /** EIP-4895: if the header declares a withdrawalsRoot, it must equal the trie root computed from
    * block.body.withdrawals (indexed like transactions/receipts). Pre-Shanghai headers have no withdrawalsRoot and no
    * withdrawals in the body — no-op.
    */
  private def validateWithdrawalsRoot(block: Block): Either[BlockError, BlockValid] =
    block.header.withdrawalsRoot match
      case None => Right(BlockValid)
      case Some(expectedRoot) =>
        val withdrawals = block.body.withdrawals.getOrElse(Seq.empty)
        val computedRoot = computeWithdrawalsRoot(withdrawals)
        if computedRoot == expectedRoot then Right(BlockValid)
        else Left(BlockWithdrawalsRootError)

  private[ethereum] def computeWithdrawalsRoot(withdrawals: Seq[Withdrawal]): ByteString =
    if withdrawals.isEmpty then BlockHeader.EmptyMpt
    else
      val serializable = new ByteArraySerializable[Withdrawal]:
        override def fromBytes(bytes: Array[Byte]): Withdrawal = bytes.toWithdrawal
        override def toBytes(input: Withdrawal): Array[Byte] = rlpEncode(WithdrawalEnc(input).toRLPEncodable)
      val stateStorage = com.chipprbots.ethereum.db.storage.StateStorage.getReadOnlyStorage(
        com.chipprbots.ethereum.db.dataSource.EphemDataSource()
      )
      val trie = com.chipprbots.ethereum.mpt.MerklePatriciaTrie[Int, Withdrawal](
        source = stateStorage
      )(using MptListValidator.intByteArraySerializable, serializable)
      val root = withdrawals.zipWithIndex.foldLeft(trie)((t, r) => t.put(r._2, r._1)).getRootHash
      ByteString(root)

  /** This method allows validations of the block with its associated receipts. It only perfoms the following
    * validations (stated on section 4.4.2 of http://paper.gavwood.com/):
    *   - BlockValidator.validateReceipts
    *   - BlockValidator.validateLogBloom
    *
    * @param blockHeader
    *   Block header to validate
    * @param receipts
    *   Receipts to be in validation process
    * @return
    *   The block if validations are ok, error otherwise
    */
  def validateBlockAndReceipts(blockHeader: BlockHeader, receipts: Seq[Receipt]): Either[BlockError, BlockValid] =
    for
      _ <- validateReceipts(blockHeader, receipts)
      _ <- validateLogBloom(blockHeader, receipts)
    yield BlockValid

  sealed trait BlockError

  case object BlockTransactionsHashError extends BlockError

  case object BlockOmmersHashError extends BlockError

  case object BlockReceiptsHashError extends BlockError

  case object BlockLogBloomError extends BlockError

  case object BlockWithdrawalsRootError extends BlockError

  /** EIP-4895: body carries withdrawals but the header did not reserve a withdrawalsRoot (pre-Shanghai header). */
  case object BlockWithdrawalsOrphanedError extends BlockError

  /** EIP-4895: header carries a withdrawalsRoot (Shanghai+) but the body has no withdrawals field. */
  case object BlockWithdrawalsMissingError extends BlockError

  case class BlockRLPSizeError(size: Long, cap: Long) extends BlockError

  /** EIP-4844: header.blobGasUsed != (blob versioned hashes in the body) x GAS_PER_BLOB. go-ethereum: "blob gas used
    * mismatch".
    */
  case class BlockBlobGasUsedError(headerBlobGasUsed: BigInt, computedBlobGasUsed: BigInt) extends BlockError

  /** EIP-4844: the body carries blobs but the header has no blobGasUsed field (pre-Cancun header). go-ethereum: "data
    * blobs present in block body".
    */
  case class BlockBlobsWithoutBlobGasError(blobCount: Int) extends BlockError

  sealed trait BlockValid

  case object BlockValid extends BlockValid
