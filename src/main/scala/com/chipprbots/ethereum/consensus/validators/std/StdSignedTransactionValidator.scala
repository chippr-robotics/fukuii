package com.chipprbots.ethereum.consensus.validators
package std

import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.consensus.validators.SignedTransactionError.*
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.BlockPreparator
import com.chipprbots.ethereum.ledger.StxLedger
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.vm.AmsterdamGas
import com.chipprbots.ethereum.vm.EvmConfig

object StdSignedTransactionValidator extends SignedTransactionValidator:

  val secp256k1n: BigInt = BigInt("115792089237316195423570985008687907852837564279074904382605163141518161494337")

  /** EIP-7825: Maximum per-transaction gas limit (2^24 = 16,777,216) */
  val TxGasLimitCap: BigInt = BigInt(1 << 24)

  /** Initial tests of intrinsic validity stated in Section 6 of YP
    *
    * @param stx
    *   Transaction to validate
    * @param senderAccount
    *   Account of the sender of the tx
    * @param blockHeader
    *   Container block
    * @param upfrontGasCost
    *   The upfront cost of the tx, unbounded (not reduced mod 2^256)
    * @param accumGasUsed
    *   Total amount of gas spent prior this transaction within the container block
    * @return
    *   Transaction if valid, error otherwise
    */
  def validate(
      stx: SignedTransaction,
      senderAccount: Account,
      blockHeader: BlockHeader,
      upfrontGasCost: BigInt,
      accumGasUsed: BigInt
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    // One counter stands for all three. That is exact before Amsterdam — the execution dimension IS the receipt sum and
    // the state dimension is empty — and for a block's first transaction at Amsterdam. Block execution passes the real
    // EIP-8037 counters through the overload below.
    validate(stx, senderAccount, blockHeader, upfrontGasCost, accumGasUsed, accumGasUsed, BigInt(0))

  /** [[validate]] with the block's gas so far in all three counters: `accumGasUsed` (the receipt sum), and EIP-8037's
    * `accumExecutionGas` and `accumStateGas`, which Amsterdam's block-capacity check reads instead
    * ([[blockGasCapacityError]]).
    */
  override def validate(
      stx: SignedTransaction,
      senderAccount: Account,
      blockHeader: BlockHeader,
      upfrontGasCost: BigInt,
      accumGasUsed: BigInt,
      accumExecutionGas: BigInt,
      accumStateGas: BigInt
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    stx.tx match
      case ft: FrameTransaction =>
        validateFrameTransaction(ft, senderAccount, blockHeader, accumExecutionGas, accumStateGas)
      case _ =>
        validateNonFrame(
          stx,
          senderAccount,
          blockHeader,
          upfrontGasCost,
          accumGasUsed,
          accumExecutionGas,
          accumStateGas
        )

  private def validateNonFrame(
      stx: SignedTransaction,
      senderAccount: Account,
      blockHeader: BlockHeader,
      upfrontGasCost: BigInt,
      accumGasUsed: BigInt,
      accumExecutionGas: BigInt,
      accumStateGas: BigInt
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    for
      _ <- validateTxTypeActivation(stx, blockHeader)
      _ <- validateBlobTransactionSupport(stx, blockHeader)
      _ <- validateChainId(stx)
      _ <- checkSyntacticValidity(stx)
      _ <- validateInitCodeSize(stx, blockHeader.number.value, blockHeader.unixTimestamp)
      _ <- validateSignature(stx, blockHeader.number.value)
      _ <- validateNonce(stx, senderAccount.nonce)
      _ <- validateGasLimitEnoughForIntrinsicGas(stx, blockHeader.number.value, blockHeader.unixTimestamp)
      _ <- validateTxGasLimitCap(stx, blockHeader.number.value, blockHeader.unixTimestamp)
      // The block's gas allowance comes before the fee, blob and balance checks, as in EELS `check_transaction`
      // (B-994): a transaction that fails both is reported as GAS_ALLOWANCE_EXCEEDED. Only the reason changes;
      // every check here is pure, so the order decides nothing about validity.
      _ <- validateBlockHasEnoughGasLimitForTx(stx, blockHeader, accumGasUsed, accumExecutionGas, accumStateGas)
      _ <- validateMaxFeeAgainstBaseFee(stx, blockHeader)
      _ <- validateBlobTransactionShape(stx, blockHeader)
      _ <- validateMaxFeePerBlobGas(stx, blockHeader)
      _ <- validateSetCodeAuthorizationListNonEmpty(stx, blockHeader)
      _ <- validateAccountHasEnoughGasToPayUpfrontCost(senderAccount.balance, upfrontGasCost)
    yield SignedTransactionValid

  /** A typed transaction (types 1 to 4) carries its chain id in the payload, and it must be the chain's. The signature
    * covers the carried id, so the sender recovers whatever it is: without this rule a transaction signed for another
    * chain executes here. go-ethereum and core-geth refuse it when they recover the sender (`Sender` in every typed
    * signer, `ErrInvalidChainId`), with no fork condition, so a block that carries one is invalid (B-849). The pool
    * already refuses it (`TxAdmission`).
    *
    * A legacy transaction's chain id is in `v`: a foreign one fails sender recovery (`SignedTransaction`
    * `extractChainId`). A frame transaction's is checked in [[validateFrameTransaction]].
    */
  private def validateChainId(
      stx: SignedTransaction
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    val carried: Option[BigInt] = stx.tx match
      case tx: TransactionWithAccessList => Some(tx.chainId)
      case tx: TransactionWithDynamicFee => Some(tx.chainId)
      case tx: BlobTransaction           => Some(tx.chainId)
      case tx: SetCodeTransaction        => Some(tx.chainId)
      case _                             => None
    val want = blockchainConfig.chainId.value
    carried.filter(_ != want) match
      case Some(have) => Left(SignedTransactionError.TransactionInvalidChainIdError(have, want))
      case None       => Right(SignedTransactionValid)

  /** EIP-8141 (pinned at 2a8d5a46, spec 033 FR-018) — a frame transaction's validity before any frame executes:
    *   - type 0x06 exists only from Bogotá (ETH). ETC refuses it at every block until ETC Fork 2 carries its ETC
    *     profile (T086);
    *   - the "Constraints" rules ([[FrameTransaction.staticViolation]]), with mode 4 only under EIP-7906 (seam off) and
    *     `nonce_keys` always empty;
    *   - "Behavior" step 1–2: `tx.chain_id == CHAINID` and `tx.nonce == state[tx.sender].nonce`;
    *   - "Blob handling": the per-transaction blob limit of EIP-7594 applies unchanged (go-ethereum
    *     `params.BlobTxMaxBlobs`, as for type 3 in [[validateBlobTransactionShape]]); each hash's version byte is a
    *     static constraint;
    *   - "Fee budget": `max_fee >= required_max_fee` at the including block's base fees;
    *   - "Block-level gas accounting": the worst case fits each EIP-8037 dimension.
    *
    * No ECDSA check (a frame transaction carries no signature) and no sender-balance check: the payer is whoever
    * APPROVEs payment during execution, and `max_cost` is collected then; an unpaid transaction is invalid at the end
    * of its validation prefix, which execution decides.
    */
  private def validateFrameTransaction(
      ft: FrameTransaction,
      senderAccount: Account,
      blockHeader: BlockHeader,
      accumExecutionGas: BigInt,
      accumStateGas: BigInt
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    val ts = blockHeader.unixTimestamp
    val config = EvmConfig.forBlock(blockHeader.number.value, ts, blockchainConfig)
    lazy val baseFee = blockHeader.baseFee.getOrElse(BigInt(0))
    lazy val blobBaseFee =
      BlobGasUtils.getBlobGasPrice(blockHeader.excessBlobGas.getOrElse(BigInt(0)), ts, blockchainConfig)
    lazy val required = FrameTransaction.requiredMaxFee(ft, baseFee, blobBaseFee)
    val limit = blockHeader.gasLimit.value
    if blockchainConfig.networkType != com.chipprbots.ethereum.utils.NetworkType.ETH || !config.eip8141Enabled then
      Left(TransactionSyntaxError("TYPE_6_TX_NOT_SUPPORTED: EIP-8141 frame transactions require Bogota activation"))
    else
      FrameTransaction.staticViolation(ft, config.eip7906Enabled) match
        case Some(why) => Left(TransactionSyntaxError(s"EIP-8141: $why"))
        case None =>
          if ft.chainId != blockchainConfig.chainId.value then
            Left(TransactionSyntaxError(s"EIP-8141: chain_id ${ft.chainId} != ${blockchainConfig.chainId.value}"))
          else if blockchainConfig.isOsakaTimestamp(ts) && ft.blobVersionedHashes.size > StxLedger.BlobTxMaxBlobs then
            Left(
              TransactionSyntaxError(
                s"EIP-8141: too many blobs (${ft.blobVersionedHashes.size} > ${StxLedger.BlobTxMaxBlobs})"
              )
            )
          else if senderAccount.nonce != UInt256(ft.nonce) then
            Left(TransactionNonceError(UInt256(ft.nonce), senderAccount.nonce))
          else if ft.maxFee < required then
            Left(TransactionSyntaxError(s"EIP-8141: max_fee ${ft.maxFee} < required_max_fee $required"))
          else frameBlockGasCapacityError(ft, limit, accumExecutionGas, accumStateGas).toLeft(SignedTransactionValid)

  /** EIP-8141 "Block-level gas accounting": whether frame transaction `ft` still fits a block whose earlier
    * transactions used `accumExecutionGas` and `accumStateGas`, `None` if it fits. Its worst case in each EIP-8037
    * dimension against that dimension's room, execution first:
    * {{{
    * executionReservation(ft) <= blockGasLimit - accumExecutionGas
    * totalStateLimit(ft)      <= blockGasLimit - accumStateGas
    * }}}
    * The one statement of the rule: [[validateFrameTransaction]] applies it, and the payload builder uses it to leave
    * out a frame transaction that can no longer fit ([[blockGasCapacityErrorFor]]). [[blockGasCapacityError]] does not
    * apply to a frame transaction: its `gasLimit` is `max_gas`, both dimensions together.
    */
  def frameBlockGasCapacityError(
      ft: FrameTransaction,
      blockGasLimit: BigInt,
      accumExecutionGas: BigInt,
      accumStateGas: BigInt
  ): Option[SignedTransactionError] =
    val execReservation = FrameTransaction.executionReservation(ft)
    lazy val stateReservation = FrameTransaction.totalStateLimit(ft)
    if execReservation > blockGasLimit - accumExecutionGas then
      Some(TransactionExecutionGasExceedsBlockCapacity(execReservation, accumExecutionGas, blockGasLimit))
    else if stateReservation > blockGasLimit - accumStateGas then
      Some(TransactionStateGasExceedsBlockCapacity(stateReservation, accumStateGas, blockGasLimit))
    else None

  /** EIP-4844 Type-3 (blob) transactions require Cancun activation. ETC never activates Cancun, so blob transactions
    * are always rejected on ETC networks.
    */
  /** Typed transactions are valid only from their fork; before it the format must be rejected.
    *   - ETH: type 1 from Berlin (block), type 2 from London (block, BlockchainConfig.isFeeMarketActive), type 4 from
    *     Prague (timestamp). Type 3 waits for Cancun on both chains, in [[validateBlobTransactionSupport]].
    *   - ETC: type 1 from Magneto (ETC's Berlin, EIP-2930), types 2 and 4 from ETC Fork 1 (the zero-base-fee fee market
    *     and EIP-7702, B-760), by block or timestamp. Type 3 waits for Cancun, which no ETC chain declares; type 6 is
    *     refused on ETC in `validateFrameTransaction` (EIP-8141's ETC profile is not implemented, T086).
    */
  private def validateTxTypeActivation(
      stx: SignedTransaction,
      blockHeader: BlockHeader
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    // Type 2 waits for the fee market (BlockchainConfig.isFeeMarketActive: London on ETH, ETC Fork 1 on ETC), type 4
    // for EIP-7702 (BlockchainConfig.isEip7702Active: Prague on ETH, ETC Fork 1 on ETC).
    //
    // ETH: go-ethereum signs a block's transactions with `types.MakeSigner(config, number, time)`. The signer for the
    // block's (number, time) accepts only the types active there (`Sender` → ErrTxTypeNotSupported otherwise), so a block
    // that carries a type-1 transaction before Berlin, a type-2 before London or a type-4 before Prague is invalid. The
    // pool's gate is TxTypeGate, on the same predicates.
    val number = blockHeader.number.value
    if blockchainConfig.networkType == com.chipprbots.ethereum.utils.NetworkType.ETH then
      stx.tx match
        case _: TransactionWithAccessList if number < blockchainConfig.forkBlockNumbers.berlinBlockNumber =>
          Left(
            SignedTransactionError.TransactionSyntaxError(
              "TYPE_1_TX_NOT_SUPPORTED: EIP-2930 access-list transactions require Berlin activation"
            )
          )
        case _: TransactionWithDynamicFee if !blockchainConfig.isFeeMarketActive(number, blockHeader.unixTimestamp) =>
          Left(
            SignedTransactionError.TransactionSyntaxError(
              "TYPE_2_TX_NOT_SUPPORTED: EIP-1559 dynamic-fee transactions require London activation"
            )
          )
        case _: SetCodeTransaction if !blockchainConfig.isEip7702Active(number, blockHeader.unixTimestamp) =>
          Left(
            SignedTransactionError.TransactionSyntaxError(
              "TYPE_4_TX_NOT_SUPPORTED: EIP-7702 set-code transactions require Prague activation"
            )
          )
        case _ => Right(SignedTransactionValid)
    else
      // core-geth (v1.12.23) signs a block's transactions with `types.MakeSigner(config, header.Number, header.Time)`
      // (core/state_processor.go:80, then TransactionToMessage → types.Sender, core/state_transition.go:151-171). Before
      // EIP2930FBlock (Magneto: 13,189,133 on ETC, 3,985,893 on Mordor; params/config_classic.go:93,
      // params/config_mordor.go:75) that is the EIP155Signer, whose Sender returns ErrTxTypeNotSupported for any
      // non-legacy type (core/types/transaction_signing.go:422-425), so the block is invalid. The bound is the pool's
      // (TxTypeGate): Magneto, or Berlin where an ETC test conf schedules Berlin instead (EvmConfig gives either the
      // EIP-2929/2930 gas rules). It reads the block's own number, never the head's.
      val magneto = blockchainConfig.forkBlockNumbers.magnetoBlockNumber
      val berlin = blockchainConfig.forkBlockNumbers.berlinBlockNumber
      val type1From = magneto.min(berlin)
      stx.tx match
        case _: TransactionWithAccessList if number < type1From =>
          // Name the fork whose block set the bound (Berlin only where a test conf schedules it before Magneto).
          val fork = if berlin < magneto then "Berlin" else "Magneto"
          Left(
            SignedTransactionError.TransactionSyntaxError(
              s"TYPE_1_TX_NOT_SUPPORTED: EIP-2930 access-list transactions require $fork activation"
            )
          )
        case _: TransactionWithDynamicFee if !blockchainConfig.isFeeMarketActive(number, blockHeader.unixTimestamp) =>
          Left(
            SignedTransactionError.TransactionSyntaxError(
              "TYPE_2_TX_NOT_SUPPORTED: EIP-1559 dynamic-fee transactions require ETC Fork 1 activation"
            )
          )
        case _: SetCodeTransaction if !blockchainConfig.isEip7702Active(number, blockHeader.unixTimestamp) =>
          Left(
            SignedTransactionError.TransactionSyntaxError(
              "TYPE_4_TX_NOT_SUPPORTED: EIP-7702 set-code transactions require ETC Fork 1 activation"
            )
          )
        case _ => Right(SignedTransactionValid)

  private def validateBlobTransactionSupport(
      stx: SignedTransaction,
      blockHeader: BlockHeader
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    stx.tx match
      // ETC: invalid at every block (B-760; the closed type lists of ETC Fork 1 and 2 exclude type 3), not only where
      // no Cancun timestamp is declared.
      case _: BlobTransaction
          if blockchainConfig.networkType != com.chipprbots.ethereum.utils.NetworkType.ETH ||
            !blockchainConfig.isCancunTimestamp(blockHeader.unixTimestamp) =>
        Left(
          SignedTransactionError.TransactionSyntaxError(
            "TYPE_3_TX_NOT_SUPPORTED: blob transactions require Cancun activation (not enabled on this network)"
          )
        )
      case _ => Right(SignedTransactionValid)

  /** EIP-1559: once the block carries a base fee, every transaction must be willing to pay it.
    *   - Types 2, 3 and 4: reject maxPriorityFeePerGas > maxFeePerGas, and maxFeePerGas < baseFee.
    *   - Types 0 and 1: the gas price is the fee cap (EIP-1559 normalises it to max_fee_per_gas =
    *     max_priority_fee_per_gas = gas_price), so gasPrice < baseFee is rejected the same way.
    *
    * go-ethereum's and core-geth's `preCheck` return ErrFeeCapTooLow for both, `GasFeeCap` being the gas price for
    * types 0 and 1; the execution-spec tests name it INSUFFICIENT_MAX_FEE_PER_GAS. A header carries a base fee from
    * London on ETH and from ETC Fork 1 on ETC, so the header itself gates the rule.
    */
  private def validateMaxFeeAgainstBaseFee(
      stx: SignedTransaction,
      blockHeader: BlockHeader
  ): Either[SignedTransactionError, SignedTransactionValid] =
    val feeFields: Option[(BigInt, BigInt)] = stx.tx match
      case dyn: com.chipprbots.ethereum.domain.TransactionWithDynamicFee =>
        Some((dyn.maxFeePerGas, dyn.maxPriorityFeePerGas))
      case bt: com.chipprbots.ethereum.domain.BlobTransaction =>
        Some((bt.maxFeePerGas, bt.maxPriorityFeePerGas))
      case sct: com.chipprbots.ethereum.domain.SetCodeTransaction =>
        Some((sct.maxFeePerGas, sct.maxPriorityFeePerGas))
      case _ => None
    feeFields match
      case None =>
        // Types 0 and 1: the gas price is the fee cap.
        blockHeader.baseFee match
          case Some(baseFee) if stx.tx.gasPrice.value < baseFee =>
            Left(
              TransactionSyntaxError(
                s"INSUFFICIENT_MAX_FEE_PER_GAS: gasPrice (${stx.tx.gasPrice.value}) < baseFee ($baseFee)"
              )
            )
          case _ => Right(SignedTransactionValid)
      case Some((maxFee, prio)) =>
        val baseFee = blockHeader.baseFee.getOrElse(BigInt(0))
        if prio > maxFee then Left(TransactionSyntaxError(s"maxPriorityFeePerGas ($prio) > maxFeePerGas ($maxFee)"))
        else if maxFee < baseFee then
          Left(
            TransactionSyntaxError(
              s"INSUFFICIENT_MAX_FEE_PER_GAS: maxFeePerGas ($maxFee) < baseFee ($baseFee)"
            )
          )
        else Right(SignedTransactionValid)

  /** EIP-4844: the blob transaction rules of go-ethereum's `preCheck` (core/state_transition.go), in its order, after
    * the base-fee check and before the blob fee cap:
    *   - a blob transaction names a recipient (ErrBlobTxCreate; EEST TYPE_3_TX_CONTRACT_CREATION);
    *   - it carries at least one versioned hash (ErrMissingBlobHashes; EEST TYPE_3_TX_ZERO_BLOBS);
    *   - from Osaka, at most `params.BlobTxMaxBlobs` = 6 of them (EIP-7594; ErrTooManyBlobs; EEST
    *     TYPE_3_TX_BLOB_COUNT_EXCEEDED). The per-block blob limit does not cover it: Osaka admits 9 blobs per block;
    *   - each versioned hash is 32 bytes with version byte VERSIONED_HASH_VERSION_KZG = 0x01
    *     (`kzg4844.IsValidVersionedHash`; EEST TYPE_3_TX_INVALID_BLOB_VERSIONED_HASH).
    *
    * A block carrying a transaction that breaks one is invalid. The consensus client's versioned-hash list does not
    * cover them on newPayload: an empty list in the block matches an empty expected list, and seven hashes match seven
    * expected ones. Gated on ETH's Cancun timestamp; blob transactions are refused before it by
    * [[validateBlobTransactionSupport]].
    */
  private def validateBlobTransactionShape(
      stx: SignedTransaction,
      blockHeader: BlockHeader
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    stx.tx match
      case bt: BlobTransaction if blockchainConfig.isCancunTimestamp(blockHeader.unixTimestamp) =>
        val hashes = bt.blobVersionedHashes
        lazy val badVersion = hashes.indexWhere { h =>
          h.value.length != 32 || h.value(0) != StxLedger.BlobCommitmentVersionKzg
        }
        if bt.receivingAddress.isEmpty then
          Left(TransactionSyntaxError("TYPE_3_TX_CONTRACT_CREATION: blob transaction of type create"))
        else if hashes.isEmpty then
          Left(TransactionSyntaxError("TYPE_3_TX_ZERO_BLOBS: blob transaction missing blob hashes"))
        else if blockchainConfig.isOsakaTimestamp(blockHeader.unixTimestamp) && hashes.size > StxLedger.BlobTxMaxBlobs
        then
          Left(
            TransactionSyntaxError(
              s"TYPE_3_TX_BLOB_COUNT_EXCEEDED: blob transaction has too many blobs (${hashes.size} > ${StxLedger.BlobTxMaxBlobs})"
            )
          )
        else if badVersion >= 0 then
          Left(
            TransactionSyntaxError(
              s"TYPE_3_TX_INVALID_BLOB_VERSIONED_HASH: blob $badVersion has invalid hash version"
            )
          )
        else Right(SignedTransactionValid)
      case _ => Right(SignedTransactionValid)

  /** EIP-7702: a set-code transaction with an empty authorization list is invalid. go-ethereum rejects it in `preCheck`
    * (core/state_transition.go `CheckSetCodeTx`, ErrEmptyAuthList), after the fee and blob checks and before `buyGas`;
    * the execution-spec tests name it TYPE_4_EMPTY_AUTHORIZATION_LIST. Gated on EIP-7702's fork
    * (`BlockchainConfig.isEip7702Active`: Prague on ETH, ETC Fork 1 on ETC).
    */
  private def validateSetCodeAuthorizationListNonEmpty(
      stx: SignedTransaction,
      blockHeader: BlockHeader
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    stx.tx match
      case sct: SetCodeTransaction
          if sct.authorizationList.isEmpty &&
            blockchainConfig.isEip7702Active(blockHeader.number.value, blockHeader.unixTimestamp) =>
        Left(
          SignedTransactionError.TransactionSyntaxError(
            "TYPE_4_EMPTY_AUTHORIZATION_LIST: EIP-7702 transaction with empty auth list"
          )
        )
      case _ => Right(SignedTransactionValid)

  /** EIP-4844: reject blob transactions whose maxFeePerBlobGas < blobBaseFee(block.excessBlobGas). go-ethereum rejects
    * with ErrMaxFeePerBlobGas. Only runs when Cancun is active (blob txs are already rejected pre-Cancun by
    * validateBlobTransactionSupport, but the Cancun gate here defends against future call-site reordering).
    */
  private def validateMaxFeePerBlobGas(
      stx: SignedTransaction,
      blockHeader: BlockHeader
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    stx.tx match
      case bt: BlobTransaction if blockchainConfig.isCancunTimestamp(blockHeader.unixTimestamp) =>
        val excessBlobGas = blockHeader.excessBlobGas.getOrElse(BigInt(0))
        val blobBaseFee = BlobGasUtils.getBlobGasPrice(excessBlobGas, blockHeader.unixTimestamp, blockchainConfig)
        if bt.maxFeePerBlobGas < blobBaseFee then
          Left(TransactionMaxFeePerBlobGasTooLow(bt.maxFeePerBlobGas, blobBaseFee))
        else Right(SignedTransactionValid)
      case _ => Right(SignedTransactionValid)

  /** Validates if the transaction is syntactically valid (lengths of the transaction fields are correct)
    *
    * @param stx
    *   Transaction to validate
    * @return
    *   Either the validated transaction or TransactionSyntaxError if an error was detected
    */
  private def checkSyntacticValidity(stx: SignedTransaction): Either[SignedTransactionError, SignedTransactionValid] =
    import LegacyTransaction.*
    import stx.*
    import stx.tx.*

    val maxNonceValue = BigInt(2).pow(8 * NonceLength) - 1
    val maxGasValue = BigInt(2).pow(8 * GasLength) - 1
    val maxValue = BigInt(2).pow(8 * ValueLength) - 1
    val maxR = BigInt(2).pow(8 * ECDSASignature.RLength) - 1
    val maxS = BigInt(2).pow(8 * ECDSASignature.SLength) - 1
    // EIP-2681: nonces >= 2^64-1 are invalid (incrementing would overflow uint64)
    val eip2681NonceCap = BigInt(2).pow(64) - 2

    if nonce > maxNonceValue then Left(TransactionSyntaxError(s"Invalid nonce: $nonce > $maxNonceValue"))
    else if nonce > eip2681NonceCap then Left(TransactionSyntaxError(s"EIP-2681: nonce $nonce >= 2^64-1"))
    else if gasLimit > GasAmount(maxGasValue) then
      Left(TransactionSyntaxError(s"Invalid gasLimit: $gasLimit > $maxGasValue"))
    else if gasPrice.value > maxGasValue then
      Left(TransactionSyntaxError(s"Invalid gasPrice: $gasPrice > $maxGasValue"))
    else if value > maxValue then Left(TransactionSyntaxError(s"Invalid value: $value > $maxValue"))
    else
      stx.signature match
        case TxSignature.Ecdsa(sig) if sig.r > maxR =>
          Left(TransactionSyntaxError(s"Invalid signatureRandom: ${sig.r} > $maxR"))
        case TxSignature.Ecdsa(sig) if sig.s > maxS =>
          Left(TransactionSyntaxError(s"Invalid signature: ${sig.s} > $maxS"))
        case TxSignature.Ecdsa(_)    => Right(SignedTransactionValid)
        case TxSignature.FrameProofs => Left(TransactionSignatureError)

  /** Validates if the transaction signature is valid as stated in appendix F in YP
    *
    * @param stx
    *   Transaction to validate
    * @param blockNumber
    *   Number of the block for this transaction
    * @return
    *   Either the validated transaction or TransactionSignatureError if an error was detected
    */
  private def validateSignature(
      stx: SignedTransaction,
      blockNumber: BigInt
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    stx.signature match
      case TxSignature.FrameProofs => Left(TransactionSignatureError)
      case TxSignature.Ecdsa(sig)  => validateEcdsaSignature(stx, sig, blockNumber)

  private def validateEcdsaSignature(
      stx: SignedTransaction,
      signature: ECDSASignature,
      blockNumber: BigInt
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    val r = signature.r
    val s = signature.s

    val beforeHomestead = blockNumber < blockchainConfig.forkBlockNumbers.homesteadBlockNumber
    val beforeEIP155 = blockNumber < blockchainConfig.forkBlockNumbers.eip155BlockNumber

    val validR = r > 0 && r < secp256k1n
    val validS = s > 0 && s < (if beforeHomestead then secp256k1n else secp256k1n / 2)

    // Validate signing schema based on transaction type
    val validSigningSchema = stx.tx match
      case _: FrameTransaction   => false // never ECDSA-signed; validateSignature refuses it before this
      case _: SetCodeTransaction =>
        // EIP-7702 Type-4 transactions use y-parity (0 or 1) for v
        signature.v == ECDSASignature.negativeYParity || signature.v == ECDSASignature.positiveYParity
      case _: TransactionWithDynamicFee =>
        // EIP-1559 Type-2 transactions use y-parity (0 or 1) for v, same as Type-1
        signature.v == ECDSASignature.negativeYParity || signature.v == ECDSASignature.positiveYParity
      case _: BlobTransaction =>
        // EIP-4844 Type-3 transactions use y-parity (0 or 1) for v, same as Type-1/Type-2
        signature.v == ECDSASignature.negativeYParity || signature.v == ECDSASignature.positiveYParity
      case _: TransactionWithAccessList =>
        // EIP-2930+ transactions use y-parity (0 or 1) for v
        signature.v == ECDSASignature.negativeYParity || signature.v == ECDSASignature.positiveYParity
      case _: LegacyTransaction =>
        val v = signature.v
        // Legacy transactions can use:
        // 1. Unprotected signatures (v = 27 or 28)
        // 2. EIP-155 protected signatures (v = chainId * 2 + 35 or chainId * 2 + 36)
        val isUnprotected = v == ECDSASignature.negativePointSign || v == ECDSASignature.positivePointSign
        val isEIP155Protected = if v >= 35 then
          // Check if v corresponds to valid EIP-155 format: v = chainId * 2 + 35 + {0,1}
          val chainIdFromV = (v - 35) / 2
          v == chainIdFromV * 2 + 35 || v == chainIdFromV * 2 + 36
        else false

        if beforeEIP155 then isUnprotected
        else isUnprotected || isEIP155Protected

    if validR && validS && validSigningSchema then Right(SignedTransactionValid)
    else Left(TransactionSignatureError)

  /** Validates if the transaction nonce matches current sender account's nonce
    *
    * @param stx
    *   Transaction to validate
    * @param senderNonce
    *   Nonce of the sender of the transaction
    * @return
    *   Either the validated transaction or a TransactionNonceError
    */
  private def validateNonce(
      stx: SignedTransaction,
      senderNonce: UInt256
  ): Either[SignedTransactionError, SignedTransactionValid] =
    if senderNonce == UInt256(stx.tx.nonce) then Right(SignedTransactionValid)
    else Left(TransactionNonceError(UInt256(stx.tx.nonce), senderNonce))

  /** Validates the initcode size for contract creation transactions (EIP-3860)
    *
    * @param stx
    *   Transaction to validate
    * @param blockHeaderNumber
    *   Number of the block where the stx transaction was included
    * @return
    *   Either the validated transaction or a TransactionInitCodeSizeError
    */
  private def validateInitCodeSize(
      stx: SignedTransaction,
      blockHeaderNumber: BigInt,
      blockHeaderTimestamp: Timestamp
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    import stx.tx
    if tx.isContractInit then
      val config = EvmConfig.forBlock(blockHeaderNumber, blockHeaderTimestamp, blockchainConfig)
      config.maxInitCodeSize match
        case Some(maxSize) if config.eip3860Enabled && tx.payload.size > maxSize =>
          Left(TransactionInitCodeSizeError(tx.payload.size, maxSize))
        case _ =>
          Right(SignedTransactionValid)
    else Right(SignedTransactionValid)

  /** Validates the gas limit is no smaller than the intrinsic gas used by the transaction — and, wherever a calldata
    * floor applies, no smaller than that floor either.
    *
    * The floor check is execution-specs `validate_transaction`'s gas rule, `max(intrinsic, calldata_floor) > tx.gas`
    * makes the transaction invalid (go-ethereum `ErrFloorDataGas`, checked in the state transition and the txpool from
    * `IsPrague`). The intrinsic error is reported first when both fail. Two floors:
    *   - Amsterdam: EIP-7976 / EIP-7981's, on EIP-2780's base.
    *   - Before Amsterdam, wherever EIP-7623 is active (ETH Prague and Osaka; ETC Fork 2 on ETC): `21,000 + 10 *
    *     tokens`, the very floor BlockPreparator charges, under the very activation predicate it charges it under
    *     ([[BlockPreparator.eip7623Active]]). Without this rule a transaction below its floor executed, was charged the
    *     floor above its own gas limit, and the negative refund wrapped in UInt256 (#1438).
    *
    * @param stx
    *   Transaction to validate
    * @param blockHeaderNumber
    *   Number of the block where the stx transaction was included
    * @return
    *   Either the validated transaction, a TransactionNotEnoughGasForIntrinsicError or a
    *   TransactionNotEnoughGasForFloorError
    */
  private def validateGasLimitEnoughForIntrinsicGas(
      stx: SignedTransaction,
      blockHeaderNumber: BigInt,
      blockHeaderTimestamp: Timestamp
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    import stx.tx
    val config = EvmConfig.forBlock(blockHeaderNumber, blockHeaderTimestamp, blockchainConfig)
    val authListSize = tx match
      case sct: SetCodeTransaction => sct.authorizationList.size
      case _                       => 0
    // EIP-2780 needs the destination, the value and the sender to decompose the base cost. `getSender` is
    // memoised and the caller recovered this sender a line earlier, so this is a cache hit rather than a
    // second ECDSA recovery. A transaction whose sender cannot be recovered fails signature validation
    // before this figure is consulted, so the fallback only has to be harmless, not meaningful.
    val sender = SignedTransaction.getSender(stx).getOrElse(Address(0))
    val txIntrinsicGas =
      config.calcTransactionIntrinsicGas(
        tx.payload,
        tx.isContractInit,
        Transaction.accessList(tx),
        authListSize,
        tx.receivingAddress,
        UInt256(tx.value),
        sender
      )
    if stx.tx.gasLimit < GasAmount(txIntrinsicGas) then
      Left(TransactionNotEnoughGasForIntrinsicError(stx.tx.gasLimit.value, txIntrinsicGas))
    else if config.eip7976Enabled then
      val floor = config.calcAmsterdamCalldataFloorGas(
        tx.payload,
        Transaction.accessList(tx),
        tx.receivingAddress,
        UInt256(tx.value),
        sender
      )
      if stx.tx.gasLimit < GasAmount(floor) then
        Left(TransactionNotEnoughGasForFloorError(stx.tx.gasLimit.value, floor))
      else Right(SignedTransactionValid)
    else if BlockPreparator.eip7623Active(blockHeaderNumber, blockHeaderTimestamp) then
      val floor = BlockPreparator.calcFloorDataGas(
        tx.payload,
        config.transactionBaseCost(tx.receivingAddress, UInt256(tx.value), sender)
      )
      if stx.tx.gasLimit < GasAmount(floor) then
        Left(TransactionNotEnoughGasForFloorError(stx.tx.gasLimit.value, floor))
      else Right(SignedTransactionValid)
    else Right(SignedTransactionValid)

  /** Validates the sender account balance contains at least the cost required in up-front payment.
    *
    * The comparison is on unbounded integers, as go-ethereum's and core-geth's `buyGas` make it: a cost that needs more
    * than 256 bits is insufficient funds ("required balance exceeds 256 bits"), never a value reduced mod 2^256. A
    * balance is at most 2^256 - 1, so `balance >= cost` rejects every such cost on its own.
    *
    * @param senderBalance
    *   Balance of the sender of the tx
    * @param upfrontCost
    *   Upfront cost of the transaction tx, unbounded
    * @return
    *   Either the validated transaction or a TransactionSenderCantPayUpfrontCostError
    */
  private def validateAccountHasEnoughGasToPayUpfrontCost(
      senderBalance: UInt256,
      upfrontCost: BigInt
  ): Either[SignedTransactionError, SignedTransactionValid] =
    if senderBalance.toBigInt >= upfrontCost then Right(SignedTransactionValid)
    else Left(TransactionSenderCantPayUpfrontCostError(upfrontCost, senderBalance))

  /** EIP-7825: Validates that the transaction gas limit does not exceed the per-tx cap (2^24 = 16.77M). Active on ETH
    * from the Osaka timestamp, on ETC from ETC Fork 2 (B-760), by `BlockchainConfig.isEip7825Active`, which its pool
    * copy, `TxAdmission.txGasLimitCapped`, also reads.
    */
  private def validateTxGasLimitCap(
      stx: SignedTransaction,
      blockHeaderNumber: BigInt,
      blockHeaderTimestamp: Timestamp
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    // EIP-7825 gas cap: ETH enables at the Osaka timestamp (per execution-specs: Prague does NOT include EIP-7825), ETC
    // at ETC Fork 2.
    val isEip7825CapActive = blockchainConfig.isEip7825Active(blockHeaderNumber, blockHeaderTimestamp)

    if blockchainConfig.isAmsterdamTimestamp(blockHeaderTimestamp) then
      // EIP-8037 REDEFINES this bound, and getting it wrong rejects every transaction the reservoir
      // exists to serve. TX_MAX_GAS_LIMIT now caps EXECUTION gas only, so `tx.gas` above it is legal —
      // the excess seeds `state_gas_reservoir`. What is capped against 2^24 is the intrinsic cost, and
      // `tx.gas` as a whole is capped against the new TX_MAX_TOTAL_GAS_LIMIT = 2^32 - 1.
      //
      // execution-specs checks the intrinsic cost and the calldata floor against 2^24 separately, after
      // both sufficiency checks (validateGasLimitEnoughForIntrinsicGas), and raises the same error for
      // either — so one comparison against their maximum is the same rule. Its TX_MAX_TOTAL_GAS_LIMIT
      // check comes before the sufficiency checks rather than after; both failing at once needs an
      // intrinsic cost above 2^32 - 1, i.e. hundreds of megabytes of calldata.
      import stx.tx
      val config = EvmConfig.forBlock(blockHeaderNumber, blockHeaderTimestamp, blockchainConfig)
      val authListSize = tx match
        case sct: SetCodeTransaction => sct.authorizationList.size
        case _                       => 0
      val sender = SignedTransaction.getSender(stx).getOrElse(Address(0))
      val intrinsic = config.calcTransactionIntrinsicGas(
        tx.payload,
        tx.isContractInit,
        Transaction.accessList(tx),
        authListSize,
        tx.receivingAddress,
        UInt256(tx.value),
        sender
      )
      val floor = config.calcAmsterdamCalldataFloorGas(
        tx.payload,
        Transaction.accessList(tx),
        tx.receivingAddress,
        UInt256(tx.value),
        sender
      )
      if tx.gasLimit.value > AmsterdamGas.TxMaxTotalGasLimit then
        Left(TransactionGasLimitExceedsCap(tx.gasLimit.value, AmsterdamGas.TxMaxTotalGasLimit))
      else if intrinsic.max(floor) > AmsterdamGas.TxMaxGasLimit then
        Left(TransactionIntrinsicCostExceedsCap(intrinsic, floor, AmsterdamGas.TxMaxGasLimit))
      else Right(SignedTransactionValid)
    else if isEip7825CapActive && stx.tx.gasLimit > GasAmount(TxGasLimitCap) then
      Left(TransactionGasLimitExceedsCap(stx.tx.gasLimit.value, TxGasLimitCap))
    else Right(SignedTransactionValid)

  /** The transaction must fit what is left of the block's gas; see [[blockGasCapacityError]].
    *
    * @param stx
    *   Transaction to validate
    * @param blockHeader
    *   Container block: its gas limit, and its timestamp for the fork
    * @return
    *   Either the validated transaction, a TransactionGasLimitTooBigError or (Amsterdam) a
    *   TransactionExecutionGasExceedsBlockCapacity / TransactionStateGasExceedsBlockCapacity
    */
  private def validateBlockHasEnoughGasLimitForTx(
      stx: SignedTransaction,
      blockHeader: BlockHeader,
      accumGasUsed: BigInt,
      accumExecutionGas: BigInt,
      accumStateGas: BigInt
  )(implicit blockchainConfig: BlockchainConfig): Either[SignedTransactionError, SignedTransactionValid] =
    blockGasCapacityError(
      stx.tx.gasLimit.value,
      blockHeader.gasLimit.value,
      blockHeader.unixTimestamp,
      accumGasUsed,
      accumExecutionGas,
      accumStateGas
    ).toLeft(SignedTransactionValid)

  /** The block-capacity rule block validation applies to `tx`: [[frameBlockGasCapacityError]] for a frame transaction,
    * [[blockGasCapacityError]] on its gas limit for every other type. For the payload builder's prune, which must leave
    * out exactly what validation would refuse.
    */
  def blockGasCapacityErrorFor(
      tx: Transaction,
      blockGasLimit: BigInt,
      blockTimestamp: Timestamp,
      accumGasUsed: BigInt,
      accumExecutionGas: BigInt,
      accumStateGas: BigInt
  )(implicit blockchainConfig: BlockchainConfig): Option[SignedTransactionError] =
    tx match
      case ft: FrameTransaction => frameBlockGasCapacityError(ft, blockGasLimit, accumExecutionGas, accumStateGas)
      case _ =>
        blockGasCapacityError(
          tx.gasLimit.value,
          blockGasLimit,
          blockTimestamp,
          accumGasUsed,
          accumExecutionGas,
          accumStateGas
        )

  /** Whether a transaction with gas limit `txGasLimit` still fits a block, given what the block's earlier transactions
    * used: `None` if it fits. The one statement of the rule — block validation applies it, and the payload builder uses
    * it to leave out transactions that can no longer fit.
    *
    * Before Amsterdam, and on every ETC fork, one counter: `txGasLimit + accumGasUsed <= blockGasLimit`, where
    * `accumGasUsed` is the receipt sum.
    *
    * Amsterdam (EIP-8037; execution-specs `check_block_gas_capacity`, go-ethereum `GasPool.CheckGasAmsterdam`) checks
    * each dimension against its own remaining budget:
    * {{{
    * min(TX_MAX_GAS_LIMIT, txGasLimit) <= blockGasLimit - accumExecutionGas   // at most 2^24 of execution per tx
    * txGasLimit                       <= blockGasLimit - accumStateGas
    * }}}
    * The receipt sum plays no part. Receipts add both dimensions while the header takes their maximum, so the sum can
    * legitimately approach twice the gas limit: the single-counter rule would reject valid Amsterdam blocks — and,
    * since execution is counted before refunds (EIP-7778) while receipts are after them, accept invalid ones.
    */
  def blockGasCapacityError(
      txGasLimit: BigInt,
      blockGasLimit: BigInt,
      blockTimestamp: Timestamp,
      accumGasUsed: BigInt,
      accumExecutionGas: BigInt,
      accumStateGas: BigInt
  )(implicit blockchainConfig: BlockchainConfig): Option[SignedTransactionError] =
    if !blockchainConfig.isAmsterdamTimestamp(blockTimestamp) then
      Option.when(txGasLimit + accumGasUsed > blockGasLimit)(
        TransactionGasLimitTooBigError(txGasLimit, accumGasUsed, blockGasLimit)
      )
    else
      val executionReservation = txGasLimit.min(AmsterdamGas.TxMaxGasLimit)
      if executionReservation > blockGasLimit - accumExecutionGas then
        Some(TransactionExecutionGasExceedsBlockCapacity(executionReservation, accumExecutionGas, blockGasLimit))
      else if txGasLimit > blockGasLimit - accumStateGas then
        Some(TransactionStateGasExceedsBlockCapacity(txGasLimit, accumStateGas, blockGasLimit))
      else None
