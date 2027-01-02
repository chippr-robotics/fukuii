package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import ethereum.ckzg4844.CKZG4844JNI
import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.consensus.engine.BlobGasUtils
import com.chipprbots.ethereum.consensus.validators.std.StdSignedTransactionValidator
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.crypto.KzgCellProofs
import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.CodeHash
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.SetCodeAuthorization
import com.chipprbots.ethereum.domain.SetCodeTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SignedTransactionWithSender
import com.chipprbots.ethereum.domain.SignedTransactionWithSender.StatelessRejection
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.Transaction
import com.chipprbots.ethereum.domain.TransactionWithAccessList
import com.chipprbots.ethereum.domain.TransactionWithDynamicFee
import com.chipprbots.ethereum.ledger.FramePrefixSimulator
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.PrefixedRLPEncodable
import com.chipprbots.ethereum.rlp.RLPEncodeable
import com.chipprbots.ethereum.rlp.RLPImplicitConversions.toEncodeable
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.NetworkType
import com.chipprbots.ethereum.vm.EvmConfig

/** Which transaction types are active at a fork point: the one statement of type activation for pool admission, the
  * RPCs and call pre-checks, per chain family.
  *
  *   - ETH: 0x1 from Berlin (`berlinBlockNumber`), 0x2 from London (`londonBlockNumber`; hive maps HIVE_FORK_LONDON
  *     onto it), 0x3 from Cancun and 0x4 from Prague (timestamps).
  *   - ETC: 0x1 from Magneto (ETC's Berlin, EIP-2930), 0x2 and 0x4 from Wasp (the zero-base-fee EIP-1559 and EIP-7702,
  *     B-760), 0x3 never (ETC schedules no Cancun), 0x6 not yet: EIP-8141's ETC profile (Stinger) is not implemented
  *     (T086, B-761). With Wasp unscheduled, ETC and Mordor accept 0x0 and 0x1 only.
  *
  * The caller names the point (spec 032 FR-005): a block's own ([[ForkPoint.of]]) for a block that exists or is being
  * built, and [[ForkPoint.admission]] for the pool and the RPCs that build a transaction for the chain head. That is
  * go-ethereum's head (`txpool.ValidateTransaction`) on ETH, and the pending block (head.number + 1, head.timestamp) on
  * ETC, where a fork from Wasp on may activate by number or by timestamp.
  */
object TxTypeGate:

  /** The fork `tx`'s type waits for at `at`, or `None` if the type is active there. */
  def inactiveFork(tx: Transaction, at: ForkPoint)(using cfg: BlockchainConfig): Option[String] =
    val isEth = cfg.networkType == NetworkType.ETH
    val ForkPoint(number, timestamp) = at
    val forks = cfg.forkBlockNumbers
    tx match
      case _: LegacyTransaction => None
      case _: TransactionWithAccessList =>
        if isEth then Option.unless(number >= forks.berlinBlockNumber)("Berlin")
        else Option.unless(number >= forks.magnetoBlockNumber.min(forks.berlinBlockNumber))("Magneto")
      case _: TransactionWithDynamicFee =>
        Option.unless(cfg.isFeeMarketActive(number, timestamp))(if isEth then "London" else "Wasp")
      // Type 3 is ETH's only: invalid at every ETC block (B-760), whatever an ETC conf's Cancun timestamp says.
      case _: BlobTransaction => Option.unless(isEth && cfg.isCancunTimestamp(timestamp))("Cancun")
      case _: SetCodeTransaction =>
        Option.unless(cfg.isEip7702Active(number, timestamp))(if isEth then "Prague" else "Wasp")
      case _: FrameTransaction =>
        if isEth then Option.unless(cfg.isBogotaTimestamp(timestamp))("Bogota")
        else Some("Stinger") // EIP-8141's ETC profile is not implemented yet (T086, B-761): refused at every block

  /** The transaction types active at `at`, as type bytes (0 = legacy). */
  def activeTypes(at: ForkPoint)(using cfg: BlockchainConfig): Set[Byte] =
    val isEth = cfg.networkType == NetworkType.ETH
    val ForkPoint(number, timestamp) = at
    val forks = cfg.forkBlockNumbers
    val type1 =
      if isEth then number >= forks.berlinBlockNumber
      else number >= forks.magnetoBlockNumber.min(forks.berlinBlockNumber)
    val type2 = cfg.isFeeMarketActive(number, timestamp)
    val type3 = isEth && cfg.isCancunTimestamp(timestamp)
    val type4 = cfg.isEip7702Active(number, timestamp)
    // EIP-8141, ETH from Bogotá only: [[inactiveFork]] refuses type 0x06 at every ETC block (T086, B-761)
    val type6 = isEth && cfg.isBogotaTimestamp(timestamp)
    Set(
      Some(0.toByte),
      Option.when(type1)(Transaction.Type01),
      Option.when(type2)(Transaction.Type02),
      Option.when(type3)(Transaction.Type03),
      Option.when(type4)(Transaction.Type04),
      Option.when(type6)(FrameTransaction.Type)
    ).flatten

/** Pool admission rules, each stated once, with go-ethereum's error for each.
  *
  * The peer path ([[PendingTransactionsManager]]'s `validateAgainstState` and the stateless filter in
  * [[SignedTransactionWithSender]]) filters on these; local submission (`eth_sendRawTransaction`, GraphQL
  * `sendRawTransaction`) runs [[validateLocal]], which applies them in go-ethereum's order
  * (`txpool.ValidateTransaction`, then `ValidateTransactionWithState`) and reports the first that fails.
  *
  * Strings are go-ethereum's (core/error.go, core/txpool/errors.go, core/txpool/validation.go,
  * core/types/transaction_signing.go), wrapped the way geth wraps them, so a client matching on geth's message prefix
  * matches ours.
  */
object TxAdmission:

  /** Why the pool refuses a transaction. `message` is go-ethereum's error text for the same condition. */
  enum Rejection(val message: String):
    /** core/types ErrTxTypeNotSupported, wrapped as txpool.ValidateTransaction wraps it. */
    case TypeNotSupported(txType: Int, fork: String)
        extends Rejection(s"transaction type not supported: type $txType rejected, pool not yet in $fork")

    /** txpool ErrOversizedData. */
    case OversizedData(size: Long, limit: Long)
        extends Rejection(s"oversized data: transaction size $size, limit $limit")

    /** core ErrMaxInitCodeSizeExceeded (EIP-3860). */
    case InitCodeTooLarge(size: BigInt, limit: BigInt)
        extends Rejection(s"max initcode size exceeded: code size $size, limit $limit")

    /** core ErrGasLimitTooHigh (EIP-7825, Osaka on ETH; Stinger on ETC). */
    case GasLimitTooHigh(cap: BigInt, gas: BigInt)
        extends Rejection(s"transaction gas limit too high (cap: $cap, tx: $gas)")

    /** txpool ErrGasLimit: the head block's gas limit is below the transaction's. */
    case ExceedsBlockGasLimit extends Rejection("exceeds block gas limit")

    /** core ErrTipAboveFeeCap. */
    case TipAboveFeeCap extends Rejection("max priority fee per gas higher than max fee per gas")

    /** txpool ErrInvalidSender wrapping types ErrInvalidChainId. */
    case InvalidChainId(have: BigInt, want: BigInt)
        extends Rejection(s"invalid sender: invalid chain id for signer: have $have want $want")

    /** txpool ErrInvalidSender wrapping types ErrInvalidSig. */
    case InvalidSignature extends Rejection("invalid sender: invalid transaction v, r, s values")

    /** core ErrNonceMax (EIP-2681). */
    case NonceMax extends Rejection("nonce has max value")

    /** core ErrIntrinsicGas. */
    case IntrinsicGasTooLow(gas: BigInt, needed: BigInt)
        extends Rejection(s"intrinsic gas too low: gas $gas, minimum needed $needed")

    /** core ErrFloorDataGas (EIP-7623; Amsterdam EIP-7976 / EIP-7981). */
    case FloorDataGasTooLow(gas: BigInt, needed: BigInt)
        extends Rejection(s"insufficient gas for floor data gas cost: gas $gas, minimum needed $needed")

    /** core ErrFloorDataGas, Amsterdam: max(intrinsic, floor) above TX_MAX_GAS_LIMIT. */
    case IntrinsicCostExceedsCap(intrinsic: BigInt, floor: BigInt)
        extends Rejection(s"insufficient gas for floor data gas cost: intrinsic cost $intrinsic, floor: $floor")

    /** txpool ErrTxGasPriceTooLow: the tip is below the pool's minimum ([[tipRejection]]). */
    case TipBelowMinimum(tip: BigInt, minimum: BigInt)
        extends Rejection(s"transaction gas price below minimum: gas tip cap $tip, minimum needed $minimum")

    /** txpool ErrTxGasPriceTooLow for the blob fee cap (params.BlobTxMinBlobGasprice = 1). */
    case BlobFeeCapBelowMinimum(cap: BigInt)
        extends Rejection(s"transaction gas price below minimum: blob fee cap $cap, minimum needed 1")

    /** txpool validateBlobSidecar. */
    case MissingSidecar extends Rejection("missing sidecar in blob transaction")

    // --- EIP-8141 frame transactions (FramePoolAdmission; texts are go-ethereum's framepool errors where it has one) ---

    /** A static constraint of EIP-8141 "Constraints" broken; the reason is `FrameTransaction.staticViolation`'s. */
    case FrameStatic(reason: String) extends Rejection(s"invalid frame transaction: $reason")

    /** framepool ErrInvalidPrefix: the validation prefix is none of the four the public mempool recognises. */
    case FramePrefix(reason: String) extends Rejection(s"unrecognized frame validation prefix: $reason")

    /** framepool ErrPrefixGasLimit: the prefix declares more than `MAX_VERIFY_GAS` or `MAX_VERIFY_STATE_GAS`. */
    case FramePrefixGasLimit(execution: BigInt, state: BigInt)
        extends Rejection(
          s"frame validation prefix exceeds gas limit: execution $execution, state $state " +
            s"(limits ${FramePoolAdmission.MaxVerifyGas}, ${FramePoolAdmission.MaxVerifyStateGas})"
        )

    /** A proof frame to a protocol verifier whose claim does not hold (the frame loop's words for the same failure). */
    case FrameClaim(frame: Int) extends Rejection(s"proof frame $frame: the claim does not hold")

    /** A frame transaction this pool does not take yet, though the EIP's mempool would: `what` needs the slice of spec
      * 033 T007 named by `slice` (deploy frames and paymasters P6, contract code P5, blobs P8). The slice is for the
      * code and its tests; the message a client reads does not carry it, so no client comes to match on a task id that
      * changes as the slices land.
      */
    case FrameNotYet(what: String, slice: String)
        extends Rejection(s"frame transaction not supported by this pool yet: $what")

    /** Direct evaluation of the validation prefix (EIP-8141 "Direct Evaluation of Protocol-Defined Frames"): frame
      * `frame` would not do what the prefix needs of it (approve, or pass the expiry check).
      */
    case FrameValidation(frame: Int, reason: String)
        extends Rejection(s"frame validation prefix fails: frame $frame: $reason")

    /** framepool ErrTraceViolation (spec 033 T007 P5): the simulated validation prefix broke a rule of EIP-8141
      * "Validation Trace Rules" or "Banned Opcodes" (`rule`, go-ethereum's words for it). The pool's policy: the
      * transaction may still be valid in a block.
      */
    case FrameTrace(rule: String) extends Rejection(s"frame validation trace violation: $rule")

    /** The simulated validation prefix makes the transaction invalid at the head, or ends without the approvals its
      * shape requires (EIP-8141 "Validation Trace Rules": a frame that reverts, a verify frame without its `APPROVE`).
      */
    case FramePrefixInvalid(reason: String) extends Rejection(s"frame validation prefix fails: $reason")

    /** EIP-8141 "Expiry Verifier Frame": the deadline is below the head's timestamp. */
    case FrameExpired(deadline: BigInt, timestamp: BigInt)
        extends Rejection(s"frame transaction expired: deadline $deadline, head timestamp $timestamp")

    /** FUKUII POLICY (B-858 S3), a peer's frame transaction only: its expiry verifier frame's deadline is below the
      * head's timestamp plus `frame-evaluation.peer-expiry-margin`, so it would most likely expire in the pool unmined.
      * Not the EIP's rule ([[FrameExpired]] is); not counted against the peer, not charged, remembered.
      */
    case FrameExpiresSoon(deadline: BigInt, timestamp: BigInt, marginSeconds: BigInt)
        extends Rejection(
          s"frame transaction expires too soon: deadline $deadline, head timestamp $timestamp, margin ${marginSeconds}s"
        )

    /** EIP-8141 "Replacement and Eviction" (framepool `checkPayer`, core ErrInsufficientFunds): the payer's balance
      * less what its other pending frame transactions reserve does not cover this one's `max_fee`.
      */
    case FramePayerExposure(payer: Address, balance: BigInt, reserved: BigInt, maxFee: BigInt)
        extends Rejection(
          s"insufficient funds for gas * price + value: payer $payer, balance $balance, reserved by pending frame " +
            s"transactions $reserved, max_fee $maxFee"
        )

    /** EIP-8141 "Non-canonical paymaster" (framepool `checkPayer`, txpool ErrInflightTxLimitReached): a `pay` frame to
      * a paymaster with code that `cap` pending transactions use already.
      */
    case FramePaymasterCap(paymaster: Address, cap: Int)
        extends Rejection(s"in-flight transaction limit reached for non-canonical paymaster $paymaster (limit $cap)")

    /** EIP-8151 "Pending Transaction Limit" (spec 033 T007 P7, `FrameSignerLimit`): the pending transactions whose
      * validation prefix recovers `signer` with ECRECOVER fill `share` (the signature-hash or the other-digest share,
      * of `pay` frames or of the others) at `limit`. go-ethereum's framepool has no such limit; the wording follows its
      * paymaster refusal (txpool ErrInflightTxLimitReached). A mempool refusal: no peer is dropped for it.
      */
    case FrameSignerCap(signer: Address, share: String, limit: Int)
        extends Rejection(
          s"in-flight transaction limit reached for recovered signer $signer ($share share, limit $limit)"
        )

    /** The pool's frame transaction capacity is full (txpool ErrUnderpriced): this one does not outrank the pooled ones
      * the EIP's eviction order would remove for it.
      */
    case FrameCapacityUnderpriced extends Rejection("transaction underpriced: frame transaction capacity reached")

    /** EIP-8141 "Replacement and Eviction": a block producer's bound on unpaid validation work. The pooled frame
      * transaction failed to pay in `attempts` payload builds on distinct parents, and is evicted as invalid.
      */
    case FrameUnpaidBuilds(attempts: Int)
        extends Rejection(s"frame transaction failed to approve payment in $attempts block-building attempts")

    /** A frame transaction the pool could not decide now, for a reason of this node's (B-858 review W1, W2): the pooled
      * frame transactions are being revalidated at a new head, or the last revalidation could not read the head's
      * state, or a read of the state failed. Retryable: not counted against a peer, not remembered, the transaction not
      * refused. go-ethereum's framepool `errUnreconciled` (`admission.go`, hegota-devnet-0 @ 94a7e8fa).
      */
    case FrameRetry(reason: String) extends Rejection(s"frame transaction not decided now: $reason; try again")

    /** framepool ErrSenderPending: one pending frame transaction per sender; another nonce is refused. */
    case FrameSenderPending extends Rejection("sender already has a pending frame transaction")

    /** core ErrNonceTooHigh, as go-ethereum's framepool wraps it: a frame transaction must take the account's nonce. */
    case NonceTooHigh(next: BigInt, nonce: BigInt)
        extends Rejection(s"nonce too high: next nonce $next, tx nonce $nonce")

    /** txpool.ValidateTransaction, set-code transactions. */
    case EmptyAuthList extends Rejection("set code tx must have at least one authorization tuple")

    /** core ErrNonceTooLow, as ValidateTransactionWithState wraps it. */
    case NonceTooLow(next: BigInt, nonce: BigInt) extends Rejection(s"nonce too low: next nonce $next, tx nonce $nonce")

    /** core ErrSenderNoEOA, as go-ethereum's `ValidateTransactionWithState` wraps it (branch hegota-devnet-0,
      * core/txpool/validation.go): a sender with code that is not an active EIP-7702 delegation
      * ([[senderCodeRejection]]).
      */
    case SenderNotEoa(sender: Address) extends Rejection(s"sender not an eoa: address $sender")

    /** core ErrInsufficientFunds, as ValidateTransactionWithState wraps it. */
    case InsufficientFunds(balance: BigInt, cost: BigInt)
        extends Rejection(
          s"insufficient funds for gas * price + value: balance $balance, tx cost $cost, overshot ${cost - balance}"
        )

    // --- Blob sidecar (txpool validateBlobSidecar / ValidateCells; before Osaka, go-ethereum v1.16 validateBlobTx) ---

    /** A blob transaction carrying no blobs. */
    case BloblessBlobTx extends Rejection("blobless blob transaction")

    /** types BlobTxSidecar.ValidateBlobCommitmentHashes: commitment count. */
    case BlobCommitmentCount(commitments: Int, hashes: Int)
        extends Rejection(s"invalid number of $commitments blob commitments compared to $hashes blob hashes")

    /** types BlobTxSidecar.ValidateBlobCommitmentHashes: a versioned hash not derived from its commitment. */
    case BlobHashMismatch(index: Int, computed: String, have: String)
        extends Rejection(s"blob $index: computed hash $computed mismatches transaction one $have")

    /** txpool ErrTxBlobLimitExceeded (from Osaka; params.BlobTxMaxBlobs). */
    case BlobLimitExceeded(count: Int, limit: Int)
        extends Rejection(s"transaction blob limit exceeded: blob count $count, limit $limit")

    /** go-ethereum v1.16 validateBlobTx's per-transaction blob cap, before Osaka (params.BlobTxMaxBlobs). */
    case TooManyBlobs(count: Int, limit: Int)
        extends Rejection(s"too many blobs in transaction: have $count, permitted $limit")

    /** txpool ErrSidecarFormatError. */
    case SidecarFormat(detail: String) extends Rejection(s"Wrong sidecar format: $detail")

    /** Blob count against another sidecar part, unwrapped (ValidateCells; v1.16 validateBlobTx). */
    case BlobCountMismatch(detail: String) extends Rejection(detail)

    /** Proof count of a pre-Osaka sidecar (v1.16 validateBlobSidecarLegacy / validateBlobSidecarOsaka). */
    case BlobProofCount(proofs: Int, expected: Int)
        extends Rejection(s"invalid number of $proofs blob proofs expected $expected")

    /** txpool ErrKZGVerificationError: cell proofs that do not verify (from Osaka). */
    case KzgVerification(cause: String) extends Rejection(s"KZG verification error: $cause")

    /** v1.16 validateBlobSidecarLegacy: a version-0 blob proof that does not verify (before Osaka). */
    case InvalidBlobProof(index: Int, cause: String) extends Rejection(s"invalid blob $index: $cause")

    /** A pre-Osaka cell proof (v1.16 VerifyCellProofs), unwrapped as go-ethereum v1.16 returns it. */
    case CellProofVerification(cause: String) extends Rejection(cause)

    /** v1.16 blobpool preCheck: a version-1 (cell proof) sidecar before Osaka. */
    case CellProofNotSupported extends Rejection("cell proof is not supported yet")

    /** The KZG verifier could not run on this node (its native library is not loaded): a fault of this node, not of the
      * transaction or of the peer that sent it. The text is the one the failed check would have reported.
      */
    case KzgUnavailable(text: String) extends Rejection(text)

    // --- Pool state (legacypool add / validateTx, blobpool validateTx) ---

    /** txpool ErrAlreadyKnown: the same transaction is already pooled. */
    case AlreadyKnown extends Rejection("already known")

    /** core ErrInsufficientFunds as ValidateTransactionWithState reports an overdraft over the sender's pending txs. */
    case InsufficientFundsQueued(balance: BigInt, spent: BigInt, cost: BigInt)
        extends Rejection(
          s"insufficient funds for gas * price + value: balance $balance, queued cost $spent, tx cost $cost, " +
            s"overshot ${spent + cost - balance}"
        )

    /** The same, for a replacement: the pending txs plus the replacement's extra cost over the tx it replaces. */
    case InsufficientFundsBumped(balance: BigInt, spent: BigInt, bump: BigInt)
        extends Rejection(
          s"insufficient funds for gas * price + value: balance $balance, queued cost $spent, tx bumped $bump, " +
            s"overshot ${spent + bump - balance}"
        )

    /** txpool ErrReplaceUnderpriced (legacypool list.Add). */
    case ReplaceUnderpriced extends Rejection("replacement transaction underpriced")

    /** txpool ErrReplaceUnderpriced with blobpool's detail. */
    case ReplaceUnderpricedDetail(detail: String) extends Rejection(s"replacement transaction underpriced: $detail")

    /** legacypool ErrOutOfOrderTxFromDelegated. */
    case OutOfOrderFromDelegated extends Rejection("gapped-nonce tx from delegated accounts")

    /** txpool ErrInflightTxLimitReached. */
    case InflightTxLimitReached extends Rejection("in-flight transaction limit reached for delegated accounts")

    /** legacypool ErrAuthorityReserved. */
    case AuthorityReserved extends Rejection("authority already reserved")

    /** txpool ErrAlreadyReserved: the sender is held by the other subpool (blob vs every other type). */
    case AlreadyReserved extends Rejection("address already reserved")

    /** FUKUII POLICY (B-1281): the sidecar alone is larger than the pool's whole budget for them. */
    case SidecarOverBudget extends Rejection("blob sidecar exceeds the pool's blob budget")

    /** FUKUII POLICY (B-1281): the sidecars are at their budget, and this transaction ranks no higher than those it
      * would push out ([[BlobEviction]]).
      */
    case BlobPoolFull extends Rejection("transaction underpriced: the blob pool is full")

    /** FUKUII POLICY (B-1344): the pool is at `tx-pool-size`, and this transaction ranks no higher than those it would
      * push out ([[PoolRanking]]).
      */
    case PoolFull extends Rejection("transaction underpriced: the pool is full")

    /** FUKUII POLICY (B-1344): `limit` transactions of the sender wait for an earlier nonce already, as this one would.
      */
    case GappedLimit(limit: Int) extends Rejection(s"sender has $limit transactions past a nonce gap, the most allowed")

    /** FUKUII POLICY (B-1281): the sender has `limit` blob transactions pooled, none at this nonce. */
    case BlobSenderLimit(limit: Int) extends Rejection(s"sender has $limit pending blob transactions, the most allowed")

  /** The tip cap a transaction offers: maxPriorityFeePerGas for the fee-market types, gasPrice otherwise. */
  def tipCap(tx: Transaction): BigInt =
    tx match
      case t: TransactionWithDynamicFee => t.maxPriorityFeePerGas
      case t: BlobTransaction           => t.maxPriorityFeePerGas
      case t: SetCodeTransaction        => t.maxPriorityFeePerGas
      case t: FrameTransaction          => t.maxPriorityFeePerGas
      case other                        => other.gasPrice.value

  /** The fee cap: maxFeePerGas for the fee-market types, gasPrice otherwise (`Transaction.gasPrice` is the fee cap). */
  def feeCap(tx: Transaction): BigInt = tx.gasPrice.value

  /** The most the sender can be charged: gas * fee cap + value, plus blob gas * blob fee cap for a blob transaction
    * (go-ethereum `Transaction.Cost`).
    *
    * A frame transaction (EIP-8141) is charged `max_cost`, never more than `max_fee`, which covers execution, state and
    * blob gas in one budget ("Fee budget"), and its payer pays it, who need not be the sender. The pool's reservation
    * keys on `max_fee` ("Replacement and Eviction"), so that is its cost here; `gas * fee cap` would round the per-gas
    * price ([[FrameTransaction]]'s `gasPrice` is `max_fee / max_gas`) below it.
    */
  def upfrontCost(tx: Transaction): BigInt =
    tx match
      case ft: FrameTransaction => ft.maxFee
      case _                    => nonFrameUpfrontCost(tx)

  private def nonFrameUpfrontCost(tx: Transaction): BigInt =
    val blobCost = tx match
      case bt: BlobTransaction =>
        BigInt(bt.blobVersionedHashes.size) *
          com.chipprbots.ethereum.consensus.engine.BlobGasUtils.GAS_PER_BLOB * bt.maxFeePerBlobGas
      case _ => BigInt(0)
    tx.gasLimit.value * feeCap(tx) + tx.value + blobCost

  /** The pool's minimum-tip rule at `head`.
    *
    * ETH-family: go-ethereum's rule. The tip CAP must reach `minTip` (geth's txpool.pricelimit). A tx whose fee cap
    * sits exactly at today's base fee pays no tip at that base fee, yet it is includable once the base fee holds or
    * falls, and geth pools and announces it (hive devp2p Transaction/InvalidTxs/LargeTxRequest).
    *
    * ETC: the tip a tx pays at the current base fee must reach 1 wei, core-geth's txpool.pricelimit default, at every
    * block. ECIP-1122's `minTip` floor was Olympia's; Olympia is retired (spec 032 slice 6) and no ETC fork carries
    * ECIP-1122 now: Wasp's zero-base-fee fee market leaves zero-price inclusion to miner policy, and no fee-policy fork
    * is in scope. So the chain conf's `min-tip` is not read on ETC. Before Wasp an ETC header has no base fee, so the
    * tip is the whole gas price.
    */
  def tipRejection(tx: Transaction, head: Option[BlockHeader])(using cfg: BlockchainConfig): Option[Rejection] =
    val isEthFamily = cfg.networkType == NetworkType.ETH
    // Read at the pending block (ForkPoint.admission; spec 032 D6): whether that block carries a base fee, the fee
    // market's (Wasp on ETC).
    val isFeeMarketActive = head.exists { h =>
      val at = ForkPoint.admission(h)
      cfg.isFeeMarketActive(at.number, at.timestamp)
    }
    val minTip = if isEthFamily then cfg.minTip else BigInt(1)
    val tip =
      if isEthFamily then tipCap(tx)
      else
        // The head's base fee, or the fork block's where the head is the block before the activation
        // (ForkPoint.admissionBaseFee). No head reads as before the fee market (no base fee, 1 wei floor), consistent
        // with `minTip` above; `baseFeeFloor` stands in only for a fee-market head that carries no base fee.
        val baseFee = head
          .flatMap(ForkPoint.admissionBaseFee)
          .getOrElse(if isFeeMarketActive then cfg.baseFeeFloor else BigInt(0))
        Transaction.effectiveGasPrice(tx, Some(baseFee)) - baseFee
    Option.when(tip < minTip)(Rejection.TipBelowMinimum(tip, minTip))

  /** [[TxTypeGate]]: `tx`'s type must be active at the pool's point for `head` ([[ForkPoint.admission]]). */
  def typeRejection(tx: Transaction, head: BlockHeader)(using cfg: BlockchainConfig): Option[Rejection] =
    TxTypeGate.inactiveFork(tx, ForkPoint.admission(head)).map(Rejection.TypeNotSupported(txType(tx), _))

  /** The largest transaction the pool takes, encoded: go-ethereum's and core-geth's legacypool `txMaxSize`, policy. */
  val MaxTxSize: Long = 128L * 1024

  /** The same for a blob transaction with its blobs: go-ethereum's blobpool `txMaxSize`. The commitments and proofs,
    * which go-ethereum counts too, are left out, so that the limit is the same with the sidecar and without it.
    */
  val MaxBlobTxSize: Long = 1024L * 1024

  private val BytesPerBlob: Long = 131_072L // EIP-4844: 4096 field elements of 32 bytes

  /** A frame transaction is not limited here: its proofs can be larger, and the pool counts its slots apart
    * (`PendingTransactionsManager.frameCapacityVictims`).
    */
  private def txSizeRejection(stx: SignedTransaction): Option[Rejection] =
    def over(size: Long, max: Long): Option[Rejection] = Option.when(size > max)(Rejection.OversizedData(size, max))
    stx.tx match
      case _: FrameTransaction => None
      case bt: BlobTransaction =>
        over(encodedSize(stx) + bt.blobVersionedHashes.size * BytesPerBlob, MaxBlobTxSize)
      case _ => over(encodedSize(stx), MaxTxSize)

  /** go-ethereum's `tx.Size()` without a sidecar: the RLP list of a legacy transaction, `type || payload` of a typed
    * one.
    */
  private def encodedSize(stx: SignedTransaction): Long =
    import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.SignedTransactionEnc
    com.chipprbots.ethereum.rlp.encode(SignedTransactionEnc(stx).toRLPEncodable).length.toLong

  /** The first rules of `txpool.ValidateTransaction`, in go-ethereum's order, which read only the transaction and the
    * head: its size, its type, its init code, its gas against EIP-7825's cap and the head's gas limit, and its tip
    * against its fee cap. The pool applies them to every transaction submitted here or sent by a peer (B-1344); one
    * back from a reorganised block meets [[returningRejection]].
    */
  def headRejection(stx: SignedTransaction, head: BlockHeader)(using cfg: BlockchainConfig): Option[Rejection] =
    val tx = stx.tx
    val at = ForkPoint.admission(head)
    txSizeRejection(stx)
      .orElse(typeRejection(tx, head))
      .orElse(initCodeRejection(tx, EvmConfig.forBlock(at.number, at.timestamp, cfg)))
      .orElse(gasCapRejection(tx, head))
      .orElse(Option.when(exceedsBlockGasLimit(tx, head))(Rejection.ExceedsBlockGasLimit))
      // A frame transaction has no per-gas fee cap to compare: `max_fee` is a total, and its per-gas view
      // (`max_fee / max_gas`) can sit below the tip cap of a valid transaction. go-ethereum skips the check for it.
      .orElse(Option.when(!tx.isInstanceOf[FrameTransaction] && feeCap(tx) < tipCap(tx))(Rejection.TipAboveFeeCap))

  /** The rules of [[headRejection]] for a transaction back from a reorganised block, as go-ethereum's reset applies
    * them: its type, and the head's gas limit. A block took it, so its size is no matter, and a fork's limit on its gas
    * or init code may be one the next block is past again.
    */
  def returningRejection(tx: Transaction, head: BlockHeader)(using cfg: BlockchainConfig): Option[Rejection] =
    typeRejection(tx, head)
      .orElse(Option.when(exceedsBlockGasLimit(tx, head))(Rejection.ExceedsBlockGasLimit))

  /** The checks against the sender's account at the head, in go-ethereum's order (`ValidateTransactionWithState`): the
    * nonce not below the account's, then the sender's code ([[senderCodeRejection]]), then the balance covering
    * [[upfrontCost]]. A nonce above the account's is not refused: the transaction waits.
    *
    * @param at
    *   the pool's point for the head ([[ForkPoint.admission]]), whose fork decides whether an EIP-7702 delegation is
    *   exempt
    * @param codeByHash
    *   the code store; read only for a sender with code
    */
  def stateRejection(
      tx: Transaction,
      sender: Address,
      account: Account,
      at: ForkPoint,
      codeByHash: CodeHash => Option[ByteString]
  )(using cfg: BlockchainConfig): Option[Rejection] =
    val next = account.nonce.toBigInt
    val balance = account.balance.toBigInt
    val cost = upfrontCost(tx)
    if tx.nonce < next then Some(Rejection.NonceTooLow(next, tx.nonce))
    else
      senderCodeRejection(tx, sender, account, at, codeByHash).orElse(
        Option.when(balance < cost)(Rejection.InsufficientFunds(balance, cost))
      )

  /** EIP-3607 in the pool, on every chain (B-859): an ECDSA-authenticated transaction whose sender has code is refused,
    * unless the code is an EIP-7702 delegation (`0xef0100 || address`) and EIP-7702 is active at `at`. It is the rule
    * block validation applies from genesis (`BlockPreparator.validateSenderIsEoa`), so such a transaction can never be
    * included; the pool used to read no sender code, so it admitted and gossiped one, and held a local one forever.
    * go-ethereum (`ValidateTransactionWithState`, branch hegota-devnet-0) and Besu (`validateForSender`) refuse it in
    * the pool the same way. core-geth's pool does not, and its block rule has no delegation exemption (B-850); neither
    * is copied, or the pool would refuse what this node's blocks accept.
    *
    * With EIP-7851 active, an ECDSA-disabled delegation (`0xef0101 || delegate`) is refused by the same test, as the
    * EIP asks: "Transaction pools must reject such transactions" (EIP-7851 @ 3e077bf4, "Validation").
    *
    * Every type but a frame transaction (EIP-8141) is ECDSA-authenticated; a frame transaction names its sender and is
    * authorised by its frames (EIP-8141 "Transaction origination"). The code is read only for a sender whose account
    * has code, so a plain EOA costs no read. A code hash the store does not hold admits, as go-ethereum's `GetCode`
    * returns empty code: block validation still refuses the transaction.
    *
    * On ETC and Mordor this refuses nothing an honest sender can make: before Wasp a key-holding address gets code only
    * by an address collision (the attack EIP-3607 is about), and from Wasp only as a delegation, which is exempt at any
    * point where one can exist in the head's state (forge's review, 2026-12-12).
    */
  def senderCodeRejection(
      tx: Transaction,
      sender: Address,
      account: Account,
      at: ForkPoint,
      codeByHash: CodeHash => Option[ByteString]
  )(using cfg: BlockchainConfig): Option[Rejection] =
    tx match
      case _: FrameTransaction                            => None
      case _ if account.codeHash == Account.EmptyCodeHash => None
      case _ =>
        codeByHash(account.codeHash)
          .filterNot(code => SetCodeTransaction.isDelegation(code) && cfg.isEip7702Active(at.number, at.timestamp))
          .map(_ => Rejection.SenderNotEoa(sender))

  /** EIP-7851 "Validation" (EIP-7851 @ 3e077bf4), the half the pool's sweep at a new head applies
    * (`PendingTransactionsManager.evictEcdsaDisabledSenders`): whether an ECDSA-authenticated transaction's sender now
    * has an ECDSA-disabled delegation, code that is exactly 23 bytes and starts with `0xef0101`. Only where EIP-7851 is
    * active at `at` (`EvmConfig.eip7851Enabled`: ETH from `bogota-timestamp`); on every other chain or fork this reads
    * nothing and finds nothing, because there a pooled sender cannot come to have code that [[senderCodeRejection]]
    * would refuse. The indicator is `SetCodeTransaction.isEcdsaDisabledDelegation`, the one definition consensus uses.
    */
  def ecdsaDisabledRejection(
      tx: Transaction,
      sender: Address,
      account: Account,
      at: ForkPoint,
      codeByHash: CodeHash => Option[ByteString]
  )(using cfg: BlockchainConfig): Option[Rejection] =
    tx match
      case _: FrameTransaction                                                   => None
      case _ if account.codeHash == Account.EmptyCodeHash                        => None
      case _ if !EvmConfig.forBlock(at.number, at.timestamp, cfg).eip7851Enabled => None
      case _ =>
        codeByHash(account.codeHash)
          .filter(SetCodeTransaction.isEcdsaDisabledDelegation)
          .map(_ => Rejection.SenderNotEoa(sender))

  /** Admission of a locally submitted transaction against the chain head, in go-ethereum's order: the stateless checks
    * of `txpool.ValidateTransaction`, then the state checks of `ValidateTransactionWithState`. Returns the sender.
    *
    * @param sidecar
    *   the sidecar a blob transaction arrived with (the EIP-4844 / EIP-7594 network form), checked by [[blobRejection]]
    * @param accountAt
    *   the sender's account in the head's state, `None` if it has none. May throw `MissingNodeException` when the
    *   head's state is not available locally; the caller reports that.
    * @param codeByHash
    *   the code store, for the rule on the sender's code ([[senderCodeRejection]])
    * @param framePrefixSimulator
    *   the simulation of an EIP-8141 validation prefix that runs code ([[FramePoolAdmission.simulationRejection]]); a
    *   caller without one refuses such a frame transaction
    * @param localBlobFrames
    *   whether a blob-carrying frame transaction is taken, with its sidecar checked by [[frameSidecarRejection]]
    *   (`txPool.local-blob-frame-transactions`, B-901); false refuses every one
    * @return
    *   the sender and its account at the head (the empty account if it has none), which the pool's own rules read
    */
  def validateLocal(
      stx: SignedTransaction,
      sidecar: Option[BlobSidecar],
      head: BlockHeader,
      accountAt: Address => Option[Account],
      codeByHash: CodeHash => Option[ByteString],
      framePrefixSimulator: Option[FramePrefixSimulator] = None,
      localBlobFrames: Boolean = false
  )(using cfg: BlockchainConfig): Either[Rejection, (Address, Account)] =
    admitLocal(stx, sidecar, head, accountAt, codeByHash, framePrefixSimulator, localBlobFrames)
      .map(a => (a.sender, a.account))

  /** What [[admitLocal]] found: the sender, its account at the head, and, for a frame transaction whose prefix was
    * simulated, the prefix's dependency set, which the pool keeps (its EIP-8151 signers among them, spec 033 T007 P7).
    */
  final case class LocalAdmitted(
      sender: Address,
      account: Account,
      frameDependencies: Option[FramePrefixSimulator.Dependencies]
  )

  /** [[validateLocal]], keeping the simulated prefix's dependency set. */
  def admitLocal(
      stx: SignedTransaction,
      sidecar: Option[BlobSidecar],
      head: BlockHeader,
      accountAt: Address => Option[Account],
      codeByHash: CodeHash => Option[ByteString],
      framePrefixSimulator: Option[FramePrefixSimulator],
      localBlobFrames: Boolean = false
  )(using cfg: BlockchainConfig): Either[Rejection, LocalAdmitted] =
    val tx = stx.tx
    val blobFrames = blobFramesTaken(localBlobFrames, head.unixTimestamp)
    val at = ForkPoint.admission(head)
    def check(failure: Option[Rejection]): Either[Rejection, Unit] = failure.toLeft(())
    for
      _ <- check(headRejection(stx, head))
      sender <- senderOf(stx)
      _ <- check(statelessRejection(stx, head))
      _ <- check(tipRejection(tx, Some(head)))
      _ <- check(blobShapeRejection(tx, sidecar, head.unixTimestamp))
      _ <- check(if blobFrames then frameSidecarRejection(tx, sidecar, head.unixTimestamp) else None)
      _ <- check(tx match
        case sct: SetCodeTransaction if sct.authorizationList.isEmpty => Some(Rejection.EmptyAuthList)
        case _                                                        => None
      )
      // EIP-8141's rules that read no state, before any state is read ("Acceptance Algorithm", steps 2, 3 and 5)
      prefix <- tx match
        // with `blobFrames` the sidecar of one that carries blobs was verified just above
        case ft: FrameTransaction => FramePoolAdmission.admission(ft, at, sidecarVerified = blobFrames).map(Some(_))
        case _                    => Right(None)
      account = accountAt(sender).getOrElse(Account.empty(cfg.accountStartNonce))
      _ <- check(tx match
        case ft: FrameTransaction => FramePoolAdmission.stateRejection(ft, account, head, accountAt)
        case _                    => stateRejection(tx, sender, account, at, codeByHash)
      )
      // a blob transaction's KZG proofs, once every cheaper rule has passed
      _ <- check(blobProofRejection(tx, sidecar, head.unixTimestamp))
      // EIP-8141 step 6: a prefix that runs code is simulated against the head (slice P5)
      deps <- (tx, prefix) match
        case (ft: FrameTransaction, Some(p)) =>
          FramePoolAdmission.simulationRejection(ft, p, account, head, framePrefixSimulator)
        case _ => Right(None)
    yield LocalAdmitted(sender, account, deps)

  private def txType(tx: Transaction): Int =
    tx match
      case _: LegacyTransaction         => 0
      case _: TransactionWithAccessList => 1
      case _: TransactionWithDynamicFee => 2
      case _: BlobTransaction           => 3
      case _: SetCodeTransaction        => 4
      case _: FrameTransaction          => 6

  private def initCodeRejection(tx: Transaction, evmConfig: EvmConfig): Option[Rejection] =
    if !tx.isContractInit || !evmConfig.eip3860Enabled then None
    else
      evmConfig.maxInitCodeSize.collect {
        case max if tx.payload.size > max => Rejection.InitCodeTooLarge(tx.payload.size, max)
      }

  /** Whether `tx` cannot fit an empty block at `head`'s gas limit. A frame transaction is reserved in each EIP-8037
    * dimension apart (EIP-8141 "Block-level gas accounting", `StdSignedTransactionValidator.validateFrameTransaction`):
    * its execution reservation and its state limit each against the gas limit, not their sum.
    */
  private def exceedsBlockGasLimit(tx: Transaction, head: BlockHeader): Boolean =
    val limit = head.gasLimit.value
    tx match
      case ft: FrameTransaction =>
        FrameTransaction.executionReservation(ft) > limit || FrameTransaction.totalStateLimit(ft) > limit
      case _ => limit < tx.gasLimit.value

  /** EIP-7825's per-transaction gas cap, as go-ethereum's pool applies it, at the pool's point for `head`
    * ([[ForkPoint.admission]]).
    */
  private def gasCapRejection(tx: Transaction, head: BlockHeader)(using cfg: BlockchainConfig): Option[Rejection] =
    val cap = StdSignedTransactionValidator.TxGasLimitCap
    Option.when(txGasLimitCapped(ForkPoint.admission(head)) && tx.gasLimit.value > cap)(
      Rejection.GasLimitTooHigh(cap, tx.gasLimit.value)
    )

  /** Whether EIP-7825 caps `tx.gas` itself at `at`: from Osaka until Amsterdam, which caps execution gas rather than
    * `tx.gas` (the Amsterdam intrinsic-cost cap is [[statelessRejection]]'s); on ETC from Stinger (B-760). The pool and
    * eth_estimateGas's ceiling (`CallTxBuilder.estimateGasCeiling`, go-ethereum gasestimator's `isOsaka &&
    * !isAmsterdam`) ask here. Block validation states the same rule in `StdSignedTransactionValidator`
    * (`validateTxGasLimitCap`); a fork that moves EIP-7825 moves both.
    */
  def txGasLimitCapped(at: ForkPoint)(using cfg: BlockchainConfig): Boolean =
    !cfg.isAmsterdamTimestamp(at.timestamp) && cfg.isEip7825Active(at.number, at.timestamp)

  /** The chain ID (typed transactions, and EIP-155 legacy ones) must be this chain's, and the signature must recover a
    * sender. go-ethereum reports both through `types.Sender`.
    */
  private def senderOf(stx: SignedTransaction)(using cfg: BlockchainConfig): Either[Rejection, Address] =
    val want = cfg.chainId.value
    val signedFor: Option[BigInt] = stx.tx match
      case _: LegacyTransaction            => SignedTransaction.legacyEip155ChainId(stx)
      case twal: TransactionWithAccessList => Some(twal.chainId)
      case twdf: TransactionWithDynamicFee => Some(twdf.chainId)
      case btx: BlobTransaction            => Some(btx.chainId)
      case sct: SetCodeTransaction         => Some(sct.chainId)
      case ft: FrameTransaction            => Some(ft.chainId)
    signedFor.filter(_ != want) match
      case Some(have) => Left(Rejection.InvalidChainId(have, want))
      case None       => SignedTransaction.getSender(stx).toRight(Rejection.InvalidSignature)

  /** The pool's stateless filter ([[SignedTransactionWithSender.statelessRejection]]) under the rules it uses for the
    * head, so a local transaction meets exactly the intrinsic-gas and floor rule a peer's does.
    */
  private def statelessRejection(stx: SignedTransaction, head: BlockHeader)(using
      cfg: BlockchainConfig
  ): Option[Rejection] = peerStatelessRejection(stx, head.unixTimestamp)

  /** Why the stateless filter drops `stx` at a head with `headTimestamp`, as the [[Rejection]] a local submission would
    * get; the pool names a peer's frame transaction it dropped there in its counters.
    */
  def peerStatelessRejection(stx: SignedTransaction, headTimestamp: Timestamp)(using
      cfg: BlockchainConfig
  ): Option[Rejection] =
    SignedTransactionWithSender
      .statelessRejection(stx, SignedTransactionWithSender.admissionRules(headTimestamp))
      .map(fromStateless)

  /** The pool's name for what the stateless filter refused. */
  def fromStateless(rejection: StatelessRejection): Rejection = rejection match
    case StatelessRejection.WrongChainId(have, want)        => Rejection.InvalidChainId(have, want)
    case StatelessRejection.NonceMax                        => Rejection.NonceMax
    case StatelessRejection.IntrinsicGasTooLow(gas, needed) => Rejection.IntrinsicGasTooLow(gas, needed)
    case StatelessRejection.FloorDataGasTooLow(gas, needed) => Rejection.FloorDataGasTooLow(gas, needed)
    case StatelessRejection.IntrinsicCostExceedsCap(i, f)   => Rejection.IntrinsicCostExceedsCap(i, f)
    case StatelessRejection.FrameStatic(reason)             => Rejection.FrameStatic(reason)

  /** The blob fee cap and the sidecar a local blob transaction arrived with, in go-ethereum's order: the pool's rules
    * for the head's fork.
    *
    * From Osaka, go-ethereum master's `validateBlobSidecar` then `ValidateCells` (core/txpool/validation.go:174-235):
    * commitments against the versioned hashes, at most `params.BlobTxMaxBlobs` blobs, a version-1 (cell proof) sidecar
    * with `CELLS_PER_EXT_BLOB` proofs per blob, at least one blob, then the cell proofs verified.
    * eth_sendRawTransaction converts a version-0 sidecar to version 1 before this, as go-ethereum's does
    * (api.go:1745-1755), so the version rule refuses only a sidecar that reaches admission otherwise.
    *
    * Before Osaka go-ethereum master has no admission path at all, so this follows v1.16's `validateBlobTx` and
    * `preCheck` (validation.go:158-207, blobpool.go:1647-1680): at least one blob, at most `params.BlobTxMaxBlobs`, the
    * blob and commitment counts against the hashes, then the proofs of the sidecar's version verified, and a version-1
    * sidecar refused.
    *
    * Two parts, so that a caller can put its other rules between them: [[blobShapeRejection]], cheap, then
    * [[blobProofRejection]], the KZG arithmetic, which assumes the first has passed.
    */
  private def blobRejection(tx: Transaction, sidecar: Option[BlobSidecar], headTimestamp: Timestamp)(using
      cfg: BlockchainConfig
  ): Option[Rejection] =
    blobShapeRejection(tx, sidecar, headTimestamp).orElse(blobProofRejection(tx, sidecar, headTimestamp))

  private def blobFeeRejection(tx: BlobTransaction): Option[Rejection] =
    Option.when(tx.maxFeePerBlobGas < 1)(Rejection.BlobFeeCapBelowMinimum(tx.maxFeePerBlobGas))

  private def blobShapeRejection(tx: Transaction, sidecar: Option[BlobSidecar], headTimestamp: Timestamp)(using
      cfg: BlockchainConfig
  ): Option[Rejection] =
    tx match
      case bt: BlobTransaction if blobFeeRejection(bt).isDefined => blobFeeRejection(bt)
      case bt: BlobTransaction =>
        sidecar match
          case None => Some(Rejection.MissingSidecar)
          case Some(sc) =>
            val hashes = bt.blobVersionedHashes.map(_.value)
            if cfg.isOsakaTimestamp(headTimestamp) then osakaShapeRejection(hashes, sc)
            else legacyShapeRejection(hashes, sc)
      case _ => None

  private def blobProofRejection(tx: Transaction, sidecar: Option[BlobSidecar], headTimestamp: Timestamp)(using
      cfg: BlockchainConfig
  ): Option[Rejection] =
    (tx, sidecar) match
      case (_: BlobTransaction, Some(sc)) =>
        if cfg.isOsakaTimestamp(headTimestamp) then osakaProofRejection(sc) else legacyProofRejection(sc)
      case _ => None

  /** The sidecar checks of [[blobRejection]] for a blob transaction a peer delivered in a PooledTransactions reply,
    * with the sidecar it came with, under the rules of the fork active at `headTimestamp`. go-ethereum runs the same
    * checks on every transaction its tx fetcher adds to the pool (txpool.ValidateTransaction, validateBlobSidecar), KZG
    * proofs included. `None` for a transaction that is not a blob transaction.
    */
  def peerSidecarRejection(tx: Transaction, sidecar: Option[BlobSidecar], headTimestamp: Timestamp)(using
      cfg: BlockchainConfig
  ): Option[Rejection] =
    blobRejection(tx, sidecar, headTimestamp)

  /** The part of [[peerSidecarRejection]] that does no KZG arithmetic: the blob fee cap, a sidecar present, its version
    * and counts, and its commitments against the versioned hashes. The pool applies it before it has the proofs
    * verified ([[SidecarVerifier]]).
    */
  def peerSidecarShapeRejection(tx: Transaction, sidecar: Option[BlobSidecar], headTimestamp: Timestamp)(using
      cfg: BlockchainConfig
  ): Option[Rejection] =
    blobShapeRejection(tx, sidecar, headTimestamp)

  /** Why a sidecar whose proofs were found good at an earlier head is not taken at a head with `headTimestamp`: the
    * rules of the fork active there, no proof verified again. A version-1 sidecar is refused before Osaka, as
    * [[peerSidecarRejection]] refuses one whose proofs hold.
    */
  def verifiedSidecarRejection(tx: Transaction, sidecar: Option[BlobSidecar], headTimestamp: Timestamp)(using
      cfg: BlockchainConfig
  ): Option[Rejection] =
    blobShapeRejection(tx, sidecar, headTimestamp).orElse(
      Option.when(!cfg.isOsakaTimestamp(headTimestamp) && sidecar.exists(_.version == BlobSidecar.Version1))(
        Rejection.CellProofNotSupported
      )
    )

  /** The checks go-ethereum's handler makes on a blob transaction a peer delivers in a PooledTransactions reply, before
    * the pool sees it (eth/handler_eth.go handleTransactions): a sidecar present, its commitments matching the
    * versioned hashes (BlobTxSidecar.ValidateBlobCommitmentHashes), and its blob count: none from an ETH72 peer, which
    * sends blob transactions without the blob payload, one per versioned hash from any earlier version. Every failure
    * drops the peer ([[dropsPeer]]). At every fork: the handler does not ask the head. `None` for a transaction that is
    * not a blob transaction.
    */
  def peerDeliveryRejection(tx: Transaction, sidecar: Option[BlobSidecar], eth72: Boolean): Option[Rejection] =
    tx match
      case bt: BlobTransaction =>
        val hashes = bt.blobVersionedHashes.map(_.value)
        sidecar match
          case None => Some(Rejection.MissingSidecar)
          case Some(sc) =>
            commitmentHashRejection(hashes, sc.commitments).orElse {
              if eth72 then
                Option.when(sc.blobs.nonEmpty)(
                  Rejection.BlobCountMismatch("received blob transaction with blob payload on eth72")
                )
              else
                Option.when(sc.blobs.size != hashes.size)(
                  Rejection.BlobCountMismatch("incorrect number of blobs (len(blobs) != len(vhashes))")
                )
            }
      case _ => None

  /** The shape of the sidecar of a blob transaction an eth/72 peer delivered without its blobs (EIP-8070), checked
    * before its cells are fetched, so that a peer cannot make this node fetch cells the sidecar could never verify:
    * between one and [[MaxBlobsPerTx]] blobs' worth of commitments, a known version, the proof count the version calls
    * for (one per blob for version 0, `CellProofsPerBlob` per blob for version 1), and each of its size. Every failure
    * is a sidecar format error, which drops the peer ([[dropsPeer]]), as go-ethereum's pool treats
    * `ErrSidecarFormatError`. Whether the version suits the fork is decided when the whole sidecar is checked
    * ([[peerSidecarRejection]]).
    */
  def bloblessSidecarRejection(tx: BlobTransaction, sc: BlobSidecar): Option[Rejection] =
    val n = tx.blobVersionedHashes.size
    val wantProofs = if sc.version == BlobSidecar.Version1 then n * CellProofsPerBlob else n
    if n == 0 || n > MaxBlobsPerTx then Some(Rejection.SidecarFormat(s"invalid number of blobs: $n"))
    else if sc.version != BlobSidecar.Version0 && sc.version != BlobSidecar.Version1 then
      Some(Rejection.SidecarFormat(s"unexpected sidecar version ${sc.version}"))
    else if sc.proofs.size != wantProofs then
      Some(Rejection.SidecarFormat(s"invalid number of ${sc.proofs.size} blob proofs expected $wantProofs"))
    else sizeRejection(sc).orElse(blobFeeRejection(tx))

  /** Whether a peer that delivered a transaction refused with `rejection` is dropped:
    *   - go-ethereum's handler drops it for a missing sidecar, commitments that do not match the versioned hashes, and
    *     a wrong blob count ([[peerDeliveryRejection]]);
    *   - its tx fetcher drops it for ErrKZGVerificationError and ErrSidecarFormatError, and stops processing its reply
    *     (eth/fetcher/tx_fetcher.go Enqueue).
    *
    * Every other refusal only leaves the transaction out. A verifier this node cannot run
    * ([[Rejection.KzgUnavailable]]) is not the peer's fault.
    *
    * An EIP-8141 frame transaction (spec 033 T007 P4) meets, from a peer, the rules local submission applies: its type
    * gate ([[typeRejection]]), then [[FramePoolAdmission.admission]] (static constraints, prefix, caps and proof
    * claims, none of which reads state), then [[FramePoolAdmission.stateRejection]] against the sender's account, then
    * [[poolRejection]]. NONE of the frame refusals drops the peer: not the static constraints, the prefix, the caps,
    * the claims, the evaluation, one pending per sender, the price bump, nor a blob-carrying frame transaction in a
    * PooledTransactions reply (refused until slice P8). go-ethereum never drops a peer for a frame transaction's
    * mempool refusal ("Mempool rules may legitimately differ between clients, so peers are throttled, never dropped",
    * eth/fetcher/tx_fetcher.go `Enqueue` @ 94a7e8fa, hegota-devnet-0), and drops one only for `ErrKZGVerificationError`
    * and `ErrSidecarFormatError`, which a blob-less frame transaction cannot raise. What drops the peer is outside this
    * function: a frame transaction whose envelope does not decode (the codec), an announcement its delivery
    * contradicts, and a blob-carrying one in a Transactions message (`SignedTransactionsFilterActor`). go-ethereum
    * throttles with a per-peer debt for a refusal that executed validation code (`txpool.ErrValidationExecuted`); this
    * pool has no per-peer debt yet (spec 033 T009), and each refusal is counted by its rule instead.
    */
  def dropsPeer(rejection: Rejection): Boolean =
    rejection match
      case Rejection.MissingSidecar                                                                          => true
      case _: Rejection.BlobCommitmentCount | _: Rejection.BlobHashMismatch | _: Rejection.BlobCountMismatch => true
      case _: Rejection.SidecarFormat | _: Rejection.KzgVerification | _: Rejection.InvalidBlobProof |
          _: Rejection.CellProofVerification =>
        true
      case _ => false

  /** params.BlobTxMaxBlobs: the pool's per-transaction blob cap, at every fork. */
  val MaxBlobsPerTx: Int = 6

  /** kzg4844.CellProofsPerBlob. */
  private val CellProofsPerBlob: Int = 128

  private def osakaShapeRejection(hashes: Seq[ByteString], sc: BlobSidecar): Option[Rejection] =
    val commitments = sc.commitments.size
    commitmentHashRejection(hashes, sc.commitments)
      .orElse(Option.when(hashes.size > MaxBlobsPerTx)(Rejection.BlobLimitExceeded(hashes.size, MaxBlobsPerTx)))
      .orElse(
        Option.when(sc.version != BlobSidecar.Version1)(
          Rejection.SidecarFormat(s"unexpected sidecar version, want: ${BlobSidecar.Version1}, got: ${sc.version}")
        )
      )
      .orElse(
        Option.when(sc.proofs.size != commitments * CellProofsPerBlob)(
          Rejection.SidecarFormat(
            s"invalid number of ${sc.proofs.size} blob proofs expected ${commitments * CellProofsPerBlob}"
          )
        )
      )
      .orElse(Option.when(sc.blobs.isEmpty)(Rejection.BloblessBlobTx))
      .orElse(
        Option.when(sc.blobs.size != commitments)(
          Rejection.BlobCountMismatch(s"invalid number of ${sc.blobs.size} blobs compared to $commitments commitments")
        )
      )
      .orElse(sizeRejection(sc))

  private def osakaProofRejection(sc: BlobSidecar): Option[Rejection] =
    kzg(KzgCellProofs.verifyCellProofs(bytes(sc.blobs), bytes(sc.commitments), bytes(sc.proofs))) match
      case Right(true)   => None
      case Right(false)  => Some(Rejection.KzgVerification("invalid proof"))
      case Left(failure) => Some(failure.rejection(Rejection.KzgVerification(_)))

  private def legacyShapeRejection(hashes: Seq[ByteString], sc: BlobSidecar): Option[Rejection] =
    val n = hashes.size
    Option
      .when(n == 0)(Rejection.BloblessBlobTx)
      .orElse(Option.when(n > MaxBlobsPerTx)(Rejection.TooManyBlobs(n, MaxBlobsPerTx)))
      .orElse(
        Option.when(sc.blobs.size != n)(
          Rejection.BlobCountMismatch(s"invalid number of ${sc.blobs.size} blobs compared to $n blob hashes")
        )
      )
      .orElse(commitmentHashRejection(hashes, sc.commitments))
      .orElse {
        val wanted = if sc.version == BlobSidecar.Version1 then n * CellProofsPerBlob else n
        Option.when(sc.proofs.size != wanted)(Rejection.BlobProofCount(sc.proofs.size, wanted))
      }
      .orElse(sizeRejection(sc))

  private def legacyProofRejection(sc: BlobSidecar): Option[Rejection] =
    if sc.version == BlobSidecar.Version1 then
      // v1.16 verifies the cell proofs in ValidateTxBasics, before preCheck refuses the version
      kzg(KzgCellProofs.verifyCellProofs(bytes(sc.blobs), bytes(sc.commitments), bytes(sc.proofs))) match
        case Right(true)   => Some(Rejection.CellProofNotSupported)
        case Right(false)  => Some(Rejection.CellProofVerification("invalid proof"))
        case Left(failure) => Some(failure.rejection(Rejection.CellProofVerification(_)))
    else
      sc.blobs.indices.iterator
        .map { i =>
          kzg(
            KzgCellProofs.verifyBlobProof(
              sc.blobs(i).toArray[Byte],
              sc.commitments(i).toArray[Byte],
              sc.proofs(i).toArray[Byte]
            )
          ) match
            case Right(true)   => None
            case Right(false)  => Some(Rejection.InvalidBlobProof(i, "invalid proof"))
            case Left(failure) => Some(failure.rejection(Rejection.InvalidBlobProof(i, _)))
        }
        .collectFirst { case Some(r) => r }

  /** The shape a sidecar must have for a blobs bundle to be built from it (B-754), whichever type carries it: a type-3
    * blob transaction, or a type-6 frame transaction with blob versioned hashes (EIP-8141 @ 2a8d5a46 "Networking": the
    * wrapper "is validated with the same rules as EIP-7594: matching counts, `commitments` corresponding to
    * `blob_versioned_hashes` via `kzg_to_versioned_hash`, and cell proof verification"). Read in the version the
    * sidecar is in, not the fork's: a version-0 sidecar held across Osaka still builds, its cell proofs computed.
    *   - at least one versioned hash, and at most `maxBlobs` (the caller's per-transaction cap for the payload's fork);
    *   - one blob and one commitment per versioned hash, each commitment hashing to its versioned hash;
    *   - one proof per blob (version 0) or `CellProofsPerBlob` per blob (version 1); no other version;
    *   - every blob, commitment and proof of its c-kzg size, so that nothing computed from them later can fail on a
    *     length.
    *
    * No KZG arithmetic: [[sidecarRejection]] adds it.
    */
  def sidecarShapeRejection(hashes: Seq[ByteString], sc: BlobSidecar, maxBlobs: Int): Option[Rejection] =
    val n = hashes.size
    Option
      .when(n == 0)(Rejection.BloblessBlobTx)
      .orElse(Option.when(n > maxBlobs)(Rejection.BlobLimitExceeded(n, maxBlobs)))
      .orElse(
        Option.when(sc.blobs.size != n)(
          Rejection.BlobCountMismatch(s"invalid number of ${sc.blobs.size} blobs compared to $n blob hashes")
        )
      )
      .orElse(commitmentHashRejection(hashes, sc.commitments))
      .orElse(
        if sc.version == BlobSidecar.Version0 then
          Option.when(sc.proofs.size != n)(Rejection.BlobProofCount(sc.proofs.size, n))
        else if sc.version == BlobSidecar.Version1 then
          Option.when(sc.proofs.size != n * CellProofsPerBlob)(
            Rejection.BlobProofCount(sc.proofs.size, n * CellProofsPerBlob)
          )
        else Some(Rejection.SidecarFormat(s"unexpected sidecar version ${sc.version}"))
      )
      .orElse(sizeRejection(sc))

  /** Every blob, commitment and proof there is, of its c-kzg size: they are fixed-length on the wire. */
  private def sizeRejection(sc: BlobSidecar): Option[Rejection] =
    def sizes(items: Seq[ByteString], size: Int, what: String): Option[Rejection] =
      items.indexWhere(_.size != size) match
        case -1 => None
        case i  => Some(Rejection.SidecarFormat(s"$what $i is ${items(i).size} bytes, not $size"))
    sizes(sc.blobs, CKZG4844JNI.BYTES_PER_BLOB, "blob")
      .orElse(sizes(sc.commitments, CKZG4844JNI.BYTES_PER_COMMITMENT, "commitment"))
      .orElse(sizes(sc.proofs, CKZG4844JNI.BYTES_PER_PROOF, "proof"))

  /** [[sidecarShapeRejection]], then the proofs verified in the sidecar's own version: each blob proof (version 0) or
    * every cell proof (version 1). For a sidecar a caller hands in to be built into a block (the `testing_*`
    * namespace), and a locally submitted frame transaction's ([[frameSidecarRejection]]); the pool's blob admission
    * ([[peerSidecarRejection]], [[validateLocal]]) has its own fork rules.
    */
  def sidecarRejection(hashes: Seq[ByteString], sc: BlobSidecar, maxBlobs: Int): Option[Rejection] =
    sidecarShapeRejection(hashes, sc, maxBlobs).orElse(
      if sc.version == BlobSidecar.Version1 then
        kzg(KzgCellProofs.verifyCellProofs(bytes(sc.blobs), bytes(sc.commitments), bytes(sc.proofs))) match
          case Right(true)   => None
          case Right(false)  => Some(Rejection.KzgVerification("invalid proof"))
          case Left(failure) => Some(failure.rejection(Rejection.KzgVerification(_)))
      else
        sc.blobs.indices.iterator
          .map { i =>
            val (blob, commitment, proof) = (sc.blobs(i), sc.commitments(i), sc.proofs(i))
            kzg(KzgCellProofs.verifyBlobProof(blob.toArray[Byte], commitment.toArray[Byte], proof.toArray[Byte])) match
              case Right(true)   => None
              case Right(false)  => Some(Rejection.InvalidBlobProof(i, "invalid proof"))
              case Left(failure) => Some(failure.rejection(Rejection.InvalidBlobProof(i, _)))
          }
          .collectFirst { case Some(r) => r }
    )

  /** Whether this node's pool takes a blob-carrying EIP-8141 frame transaction submitted to it at a head with
    * `headTimestamp` (B-901): the operator asked for it (`txPool.local-blob-frame-transactions`), and type 0x06 is
    * active, from Bogotá on an ETH chain. Never on ETC, whatever the setting.
    */
  def blobFramesTaken(localBlobFrames: Boolean, headTimestamp: Timestamp)(using cfg: BlockchainConfig): Boolean =
    localBlobFrames && cfg.networkType == NetworkType.ETH && cfg.isBogotaTimestamp(headTimestamp)

  /** The sidecar a blob-carrying EIP-8141 frame transaction was submitted with (B-901). EIP-8141 @ 2a8d5a46
    * "Networking": the wrapper "is validated with the same rules as EIP-7594: matching counts, `commitments`
    * corresponding to `blob_versioned_hashes` via `kzg_to_versioned_hash`, and cell proof verification". A sidecar must
    * be there, in wrapper version 1 (EIP-8141 names no other), with at most the blobs a transaction may carry at
    * `headTimestamp`, and pass [[sidecarRejection]]. `None` for any other transaction, a frame transaction without blob
    * versioned hashes among them.
    */
  def frameSidecarRejection(tx: Transaction, sidecar: Option[BlobSidecar], headTimestamp: Timestamp)(using
      cfg: BlockchainConfig
  ): Option[Rejection] =
    tx match
      case ft: FrameTransaction if ft.blobVersionedHashes.nonEmpty =>
        sidecar match
          case None => Some(Rejection.MissingSidecar)
          case Some(sc) if sc.version != BlobSidecar.Version1 =>
            Some(
              Rejection.SidecarFormat(s"unexpected sidecar version, want: ${BlobSidecar.Version1}, got: ${sc.version}")
            )
          case Some(sc) =>
            sidecarRejection(ft.blobVersionedHashes.map(_.value), sc, BlobGasUtils.maxBlobsPerTx(headTimestamp, cfg))
      case _ => None

  /** types BlobTxSidecar.ValidateBlobCommitmentHashes: one commitment per versioned hash, each hash
    * `kzg_to_versioned_hash` of its commitment.
    */
  private def commitmentHashRejection(hashes: Seq[ByteString], commitments: Seq[ByteString]): Option[Rejection] =
    if commitments.size != hashes.size then Some(Rejection.BlobCommitmentCount(commitments.size, hashes.size))
    else
      hashes.indices.iterator
        .map { i =>
          val computed = ByteString(0x01.toByte) ++ ByteString(crypto.sha256(commitments(i).toArray[Byte]).drop(1))
          Option.when(computed != hashes(i))(Rejection.BlobHashMismatch(i, hex(computed), hex(hashes(i))))
        }
        .collectFirst { case Some(r) => r }

  private def bytes(items: Seq[ByteString]): Seq[Array[Byte]] = items.map(_.toArray[Byte])

  private def hex(b: ByteString): String = "0x" + Hex.toHexString(b.toArray[Byte])

  /** Why a c-kzg-4844 call gave no answer: `Invalid` when c-kzg refused its input (`C_KZG_BADARGS`), or our own code
    * did before it; `Unavailable` when the node could not run it: c-kzg failing otherwise (no memory, no trusted setup)
    * or its native library not loaded. Either way the reason text is the exception's message, as go-ethereum reports a
    * KZG error.
    */
  private[transactions] enum KzgFailure(val cause: String):
    case Invalid(text: String) extends KzgFailure(text)
    case Unavailable(text: String) extends KzgFailure(text)

    /** The rejection `refused` makes of the cause; for `Unavailable`, the same text as [[Rejection.KzgUnavailable]]. */
    def rejection(refused: String => Rejection): Rejection =
      this match
        case Invalid(text)     => refused(text)
        case Unavailable(text) => Rejection.KzgUnavailable(refused(text).message)

  /** Run a c-kzg-4844 call, its failure as a [[KzgFailure]]. */
  private[transactions] def kzg[A](f: => A): Either[KzgFailure, A] =
    try Right(f)
    catch
      case e @ (_: Exception | _: LinkageError) =>
        val cause = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
        val badInput = e match
          case kzg: ethereum.ckzg4844.CKZGException =>
            kzg.getError == ethereum.ckzg4844.CKZGException.CKZGError.C_KZG_BADARGS
          case _: IllegalArgumentException | _: IndexOutOfBoundsException => true
          case _                                                          => false
        Left(if badInput then KzgFailure.Invalid(cause) else KzgFailure.Unavailable(cause))

  // ---------------------------------------------------------------------------------------------------------------
  // Pool state: the rules that read what the pool already holds (legacypool add/validateTx, blobpool validateTx)
  // ---------------------------------------------------------------------------------------------------------------

  /** What the pool holds that the pool-state rules read for one transaction.
    *
    * @param senderTxs
    *   every pooled transaction from the sender (the transaction itself excluded)
    * @param hasPendingAuthorization
    *   a pooled set-code transaction names the sender as an authority (go-ethereum `lookup.hasAuth`)
    * @param pooledFrom
    *   the pooled transactions from an address, for the authority reservation rule
    */
  final case class PoolView(
      senderTxs: Seq[Transaction],
      hasPendingAuthorization: Boolean,
      pooledFrom: Address => Seq[Transaction]
  )

  /** Whether the pool-state rules ([[poolRejection]]) apply on this chain: ETH-family chains. On ETC the pool keeps its
    * behaviour from before (#1629 S0b keeps ETC to the RPC fee cap and the unprotected-tx default); core-geth's
    * legacypool has the same already-known, overdraft and price-bump rules.
    */
  def poolStateRulesApply(using cfg: BlockchainConfig): Boolean = cfg.networkType == NetworkType.ETH

  /** The rules go-ethereum's pool applies against what it already holds, in its order (legacypool `add`: already known,
    * then `validateTx`'s overdraft and `validateAuth`, then the subpool reservation, then the replacement price bump;
    * blobpool `addLocked`: `validateTx`, then the reservation). The sender's nonce and balance at the head
    * ([[stateRejection]]) are checked before this.
    *
    * go-ethereum's "pending" list is the sender's executable run: pooled transactions with consecutive nonces from the
    * account's. Only those count toward the overdraft and the delegation limit; a gapped (queued) transaction does not.
    *
    * go-ethereum keeps blob transactions and every other type in separate subpools, and each subpool reads only its own
    * transactions; so do the overdraft, delegation and replacement rules here (the sender's transactions of the same
    * subpool). A sender belongs to one subpool at a time ([[reservationRejection]]), so this narrows nothing except for
    * a transaction the reservation refuses, which then meets the earlier rules as go-ethereum's subpool sees it.
    *
    * Not modelled: go-ethereum's legacypool evicts by price when full. Blob transactions do here ([[BlobEviction]]).
    */
  def poolRejection(
      tx: Transaction,
      alreadyKnown: Boolean,
      account: Account,
      pool: PoolView,
      head: BlockHeader,
      priceBump: Int,
      blobPriceBump: Int
  )(using cfg: BlockchainConfig): Option[Rejection] =
    tx match
      case ft: FrameTransaction => framePoolRejection(ft, alreadyKnown, pool, priceBump)
      case _ => nonFramePoolRejection(tx, alreadyKnown, account, pool, head, priceBump, blobPriceBump)

  /** EIP-8141's pool-state rules for a frame transaction, in go-ethereum's framepool order (`precheck`, `commit`):
    * already known; a sender a pooled set-code transaction names as an authority (`hasPendingAuth`,
    * txpool.ErrInflightTxLimitReached); a sender with pooled transactions of another type (its subpool reservation,
    * ErrAlreadyReserved); then one pending frame transaction per sender ("Acceptance Algorithm", step 4): another nonce
    * is refused, and the same nonce replaces it only with both `max_fee` and `max_priority_fee_per_gas` raised by the
    * price bump ("Replacement and Eviction"). The payer's balance covering this transaction's `max_fee` is checked
    * against the head's state ([[FramePoolAdmission.stateRejection]]); what the payer's other pending frame
    * transactions reserve, the non-canonical paymaster cap and the frame capacity are the pool's, applied after these
    * (`PendingTransactionsManager.framePoolAdmits`, [[FramePoolAdmission.payerRejection]]; slice P6).
    */
  private def framePoolRejection(
      tx: FrameTransaction,
      alreadyKnown: Boolean,
      pool: PoolView,
      priceBump: Int
  ): Option[Rejection] =
    val (frames, others) = pool.senderTxs.partition(_.isInstanceOf[FrameTransaction])
    if alreadyKnown then Some(Rejection.AlreadyKnown)
    else if pool.hasPendingAuthorization then Some(Rejection.InflightTxLimitReached)
    else if others.nonEmpty then Some(Rejection.AlreadyReserved)
    else if frames.exists(_.nonce != tx.nonce) then Some(Rejection.FrameSenderPending)
    else replacementRejection(tx, frames, priceBump, priceBump)

  private def nonFramePoolRejection(
      tx: Transaction,
      alreadyKnown: Boolean,
      account: Account,
      pool: PoolView,
      head: BlockHeader,
      priceBump: Int,
      blobPriceBump: Int
  )(using cfg: BlockchainConfig): Option[Rejection] =
    val subpool = pool.copy(senderTxs = pool.senderTxs.filter(isBlob(_) == isBlob(tx)))
    val run = executableRun(subpool.senderTxs, account.nonce.toBigInt)
    Option
      .when(alreadyKnown)(Rejection.AlreadyKnown)
      .orElse(overdraftRejection(tx, account, run))
      .orElse(Option.when(TxTypeGate.activeTypes(ForkPoint.admission(head)).contains(Transaction.Type04))(()).flatMap {
        _ =>
          delegationRejection(tx, account, subpool, run).orElse(authorityRejection(tx, pool))
      })
      .orElse(reservationRejection(tx, account, pool.senderTxs))
      .orElse(replacementRejection(tx, subpool.senderTxs, priceBump, blobPriceBump))

  private def isBlob(tx: Transaction): Boolean = tx.isInstanceOf[BlobTransaction]

  /** The pool-state rules that read only the pool, for a peer's transaction the pool takes while the head's state
    * cannot be read (B-907): before, none applied there, and one sender could hold transactions of two subpools.
    * go-ethereum has no such path: its legacypool reads `pool.currentState`, its framepool refuses with
    * `errUnreconciled`, and its reserver (`core/txpool/reserver.go`, hegota-devnet-0 @ 94a7e8fa) is an address map that
    * reads no state at all, held in `add` whatever the state (legacypool.go:686-697, blobpool.go:2187).
    *
    *   - the subpool reservation ([[reservationRejection]]): a frame transaction pooled holds its sender, and a blob
    *     and a non-blob transaction hold each other. Against a blob transaction the sender's executable run needs the
    *     account's nonce; without it any pooled blob transaction holds the sender: a nonce-gapped one, which
    *     go-ethereum's gapped buffer does not reserve, over-refuses until the state is read again;
    *   - an authority of a set-code transaction already holding two pooled transactions or a blob one
    *     ([[authorityRejection]]), where type 0x04 is active at `head`; no head, not applied.
    *
    * The rules that need the state stay off: the overdraft (the balance), the delegation limit (the sender's code and
    * nonce). A replacement is not taken without the state, nor a frame transaction
    * (`PendingTransactionsManager.validateAgainstState`), so the price bump and the frame rules have nothing to judge
    * here.
    */
  /** Whether [[poolOnlyRejection]]'s reservation holds `tx` only for its sender's pooled blob transactions: a tx of
    * neither the blob nor the frame subpool, with no frame transaction pooled for the sender (B-907 review N1). This is
    * the one case the head's state would decide: there a blob transaction holds a non-blob one only while it is
    * executable ([[executableRun]]), and without the state any pooled blob holds it. The refusal is the node's
    * conservative choice for its own unreadable state, not the peer's doing.
    */
  def reservedOnlyByBlob(tx: Transaction, pool: PoolView): Boolean =
    !isBlob(tx) && !tx.isInstanceOf[FrameTransaction] &&
      !pool.senderTxs.exists(_.isInstanceOf[FrameTransaction]) && pool.senderTxs.exists(isBlob)

  def poolOnlyRejection(tx: Transaction, pool: PoolView, head: Option[BlockHeader])(using
      cfg: BlockchainConfig
  ): Option[Rejection] =
    val held =
      pool.senderTxs.exists(_.isInstanceOf[FrameTransaction]) ||
        (tx.isInstanceOf[FrameTransaction] && pool.senderTxs.nonEmpty) ||
        (if isBlob(tx) then pool.senderTxs.exists(!isBlob(_)) else pool.senderTxs.exists(isBlob))
    Option
      .when(held)(Rejection.AlreadyReserved)
      .orElse(
        head
          .filter(h => TxTypeGate.activeTypes(ForkPoint.admission(h)).contains(Transaction.Type04))
          .flatMap(_ => authorityRejection(tx, pool))
      )

  /** The sender's pooled transactions with consecutive nonces from `next`, in nonce order: go-ethereum's executable
    * ("pending") run. Its length past `next` is the pool's next nonce for the sender (legacypool `pendingNonces`).
    */
  def executableRun(senderTxs: Seq[Transaction], next: BigInt): Seq[Transaction] =
    val byNonce = senderTxs.map(t => t.nonce -> t).toMap
    Iterator.iterate(next)(_ + 1).map(byNonce.get).takeWhile(_.isDefined).flatten.toSeq

  /** go-ethereum's subpool reservation (core/txpool/reserver.go `ReservationHandle.Hold`, txpool.ErrAlreadyReserved): a
    * sender's transactions live in one subpool, blob or legacy (every other type), and a transaction for the other
    * subpool is refused until the sender has none left in the holding one. legacypool `add` holds the sender for any
    * pooled transaction, pending or queued (legacypool.go:676-697); blobpool `addLocked` holds it for its indexed
    * transactions, which are the sender's consecutive run from the account nonce (a nonce-gapped blob transaction waits
    * in blobpool's `gapped` buffer, unreserved; blobpool.go:2100-2161).
    *
    * Nothing is held here: the rule reads what the pool holds now, so the reservation lifts as soon as the sender's
    * last transaction of the holding subpool leaves the pool (go-ethereum `Release` on removal).
    *
    * Where fukuii's one pool differs: go-ethereum takes a nonce-gapped blob transaction into blobpool's gapped buffer
    * even while legacypool holds the sender (it fails `Hold` only on promotion and is dropped then); here it is refused
    * at once, a harmless over-refusal. And a non-blob transaction at the nonce of a pooled gapped blob transaction is
    * not reserved against, so it takes that blob transaction's place (the local path's `addOrOverride` keeps one
    * transaction per sender and nonce, and a peer's transaction at a pooled nonce replaces the pooled one, B-875);
    * go-ethereum keeps both until the gapped one is dropped.
    */
  private def reservationRejection(tx: Transaction, account: Account, senderTxs: Seq[Transaction]): Option[Rejection] =
    // EIP-8141: go-ethereum's framepool holds its sender as the other subpools do, so a sender with a pooled frame
    // transaction takes no other type until it leaves ([[framePoolRejection]] is the other direction).
    val held =
      senderTxs.exists(_.isInstanceOf[FrameTransaction]) ||
        (if isBlob(tx) then senderTxs.exists(!isBlob(_))
         else executableRun(senderTxs.filter(isBlob), account.nonce.toBigInt).nonEmpty)
    Option.when(held)(Rejection.AlreadyReserved)

  /** The overdraft rule ([[overdraftRejection]]) alone, for a transaction that replaces one of `senderTxs` (every
    * pooled transaction from the sender, the transaction itself excluded) at its nonce: the rule ETC applies to a
    * replacement, which takes no other pool-state rule (B-875 review W3). core-geth's legacypool checks the same
    * through `ValidateTransactionWithState`'s `ExistingExpenditure` and `ExistingCost` (core/txpool/validation.go, the
    * callbacks at legacypool.go `validateTx`), against the sender's executable ("pending") run of the same subpool.
    * `None` when nothing pooled is at the transaction's nonce: a new nonce is not checked here.
    */
  def replacementOverdraftRejection(tx: Transaction, account: Account, senderTxs: Seq[Transaction]): Option[Rejection] =
    val subpool = senderTxs.filter(isBlob(_) == isBlob(tx))
    if !subpool.exists(_.nonce == tx.nonce) then None
    else overdraftRejection(tx, account, executableRun(subpool, account.nonce.toBigInt))

  /** `ValidateTransactionWithState` (validation.go:293-315): the balance covers the pending transactions plus this one,
    * or, for a replacement, plus its extra cost over the transaction it replaces.
    */
  private def overdraftRejection(tx: Transaction, account: Account, run: Seq[Transaction]): Option[Rejection] =
    val balance = account.balance.toBigInt
    val spent = run.map(upfrontCost).sum
    val cost = upfrontCost(tx)
    run.find(_.nonce == tx.nonce) match
      case Some(prev) =>
        val bump = cost - upfrontCost(prev)
        Option.when(balance < spent + bump)(Rejection.InsufficientFundsBumped(balance, spent, bump))
      case None =>
        Option.when(balance < spent + cost)(Rejection.InsufficientFundsQueued(balance, spent, cost))

  /** `checkDelegationLimit` (legacypool.go:603-623; blobpool.go:1582-1609): a sender that is delegated (has code) or
    * that a pooled set-code transaction authorizes may have one in-flight transaction. legacypool: with nothing pending
    * the transaction must take the account's nonce, otherwise it may only replace a pending one. blobpool: one pooled
    * transaction, which this one may replace.
    */
  private def delegationRejection(
      tx: Transaction,
      account: Account,
      pool: PoolView,
      run: Seq[Transaction]
  ): Option[Rejection] =
    if account.codeHash == Account.EmptyCodeHash && !pool.hasPendingAuthorization then None
    else
      tx match
        case _: BlobTransaction =>
          pool.senderTxs match
            case Seq()                               => None
            case Seq(only) if only.nonce == tx.nonce => None
            case _                                   => Some(Rejection.InflightTxLimitReached)
        case _ =>
          if run.isEmpty then Option.when(tx.nonce != account.nonce.toBigInt)(Rejection.OutOfOrderFromDelegated)
          else Option.unless(run.exists(_.nonce == tx.nonce))(Rejection.InflightTxLimitReached)

  /** `validateAuth` (legacypool.go:627-660): no authority of a set-code transaction may have more than one pooled
    * transaction, nor one in the blob subpool (go-ethereum's reserver holds a blob sender for the blob pool).
    */
  private def authorityRejection(tx: Transaction, pool: PoolView): Option[Rejection] =
    tx match
      case sct: SetCodeTransaction =>
        setCodeAuthorities(sct).iterator
          .map(pool.pooledFrom)
          .collectFirst {
            case txs if txs.size > 1 || txs.exists(_.isInstanceOf[BlobTransaction]) => Rejection.AuthorityReserved
          }
      case _ => None

  /** Replacing a pooled transaction of the same nonce. legacypool `list.Add` (list.go:303-326): both the fee cap and
    * the tip cap must rise, each to at least `(100 + legacyPriceBump)%` of the old (legacypool DefaultConfig.PriceBump
    * 10). blobpool `validateTx` (blobpool.go:1659-1693): the same for the fee cap, tip cap and blob fee cap, with its
    * detailed messages, at blobpool's own bump (blobpool/config.go DefaultConfig.PriceBump 100: "either have patience
    * or be aggressive").
    */
  private[transactions] def replacementRejection(
      tx: Transaction,
      senderTxs: Seq[Transaction],
      legacyPriceBump: Int,
      blobPriceBump: Int
  ): Option[Rejection] =
    senderTxs.find(_.nonce == tx.nonce).flatMap { old =>
      def thresholdAt(bump: Int)(v: BigInt): BigInt = v * (100 + bump) / 100
      (tx, old) match
        case (b: BlobTransaction, o: BlobTransaction) =>
          val priceBump = blobPriceBump
          val threshold = thresholdAt(priceBump)
          val (feeCap0, tip0, blob0) = (feeCap(o), tipCap(o), o.maxFeePerBlobGas)
          val (feeCap1, tip1, blob1) = (feeCap(b), tipCap(b), b.maxFeePerBlobGas)
          def detail(s: String) = Some(Rejection.ReplaceUnderpricedDetail(s))
          if feeCap1 <= feeCap0 then detail(s"new tx gas fee cap $feeCap1 <= $feeCap0 queued")
          else if tip1 <= tip0 then detail(s"new tx gas tip cap $tip1 <= $tip0 queued")
          else if blob1 <= blob0 then detail(s"new tx blob gas fee cap $blob1 <= $blob0 queued")
          else if feeCap1 < threshold(feeCap0) then
            detail(s"new tx gas fee cap $feeCap1 < $feeCap0 queued + $priceBump% replacement penalty")
          else if tip1 < threshold(tip0) then
            detail(s"new tx gas tip cap $tip1 < $tip0 queued + $priceBump% replacement penalty")
          else if blob1 < threshold(blob0) then
            detail(s"new tx blob gas fee cap $blob1 < $blob0 queued + $priceBump% replacement penalty")
          else None
        // EIP-8141 "Replacement and Eviction": both `max_fee` (a total, not per gas) and the tip cap rise by the bump;
        // go-ethereum framepool `bumped`, cross-multiplied, so a fractional bump is not rounded down.
        case (f: FrameTransaction, o: FrameTransaction) =>
          def bumped(old: BigInt, next: BigInt) =
            next > old && next * 100 >= old * (100 + legacyPriceBump)
          Option.unless(bumped(o.maxFee, f.maxFee) && bumped(o.maxPriorityFeePerGas, f.maxPriorityFeePerGas))(
            Rejection.ReplaceUnderpriced
          )
        case _ =>
          val threshold = thresholdAt(legacyPriceBump)
          val raised = feeCap(tx) > feeCap(old) && tipCap(tx) > tipCap(old)
          val bumped = feeCap(tx) >= threshold(feeCap(old)) && tipCap(tx) >= threshold(tipCap(old))
          Option.unless(raised && bumped)(Rejection.ReplaceUnderpriced)
    }

  /** go-ethereum `Transaction.SetCodeAuthorities`: each authorization's authority (`SetCodeAuthorization.Authority`:
    * homestead-canonical signature values, then recovery; chain id and nonce are not checked), deduplicated, skipping
    * those that do not recover.
    */
  def setCodeAuthorities(tx: SetCodeTransaction): Seq[Address] =
    tx.authorizationList.flatMap(authority).distinct

  private val Secp256k1N: BigInt = BigInt("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16)

  private def authority(auth: SetCodeAuthorization): Option[Address] =
    val valuesOk = (auth.v == 0 || auth.v == 1) && auth.r > 0 && auth.r < Secp256k1N &&
      auth.s > 0 && auth.s <= Secp256k1N / 2
    Option.when(valuesOk)(()).flatMap { _ =>
      val sigHash = crypto.kec256(
        rlp.encode(
          PrefixedRLPEncodable(
            0x05,
            RLPList(toEncodeable(auth.chainId), toEncodeable(auth.address.toArray), toEncodeable(auth.nonce))
          )
        )
      )
      val pointSign = if auth.v == 0 then ECDSASignature.negativePointSign else ECDSASignature.positivePointSign
      ECDSASignature(auth.r, auth.s, BigInt(pointSign))
        .publicKey(sigHash)
        .map(key => Address(crypto.kec256(key).drop(12)))
    }

/** A blob transaction's sidecar as it arrived in network form: EIP-4844's `[tx, blobs, commitments, proofs]` (version
  * 0) or EIP-7594's `[tx, version, blobs, commitments, cell_proofs]` (version 1).
  */
final case class BlobSidecar(
    version: Int,
    blobs: Seq[ByteString],
    commitments: Seq[ByteString],
    proofs: Seq[ByteString]
)

object BlobSidecar:
  val Version0: Int = 0
  val Version1: Int = 1

  /** The sidecar of a blob transaction in network form (type byte, then the wrapper list). Fails on a wrapper whose
    * parts are not lists of byte strings.
    */
  def fromNetworkForm(networkForm: Array[Byte]): Either[String, BlobSidecar] =
    def items(e: RLPEncodeable, what: String): Either[String, Seq[ByteString]] =
      e match
        case l: RLPList =>
          l.items.foldLeft[Either[String, Seq[ByteString]]](Right(Vector.empty)) {
            case (acc, RLPValue(b)) => acc.map(_ :+ ByteString(b))
            case (_, _)             => Left(s"blob sidecar $what: not a byte string")
          }
        case _ => Left(s"blob sidecar $what: not a list")
    rlp.rawDecodeExact(networkForm.drop(1)) match
      case l: RLPList if l.items.size == 4 =>
        for
          b <- items(l.items(1), "blobs")
          c <- items(l.items(2), "commitments")
          p <- items(l.items(3), "proofs")
        yield BlobSidecar(Version0, b, c, p)
      case l: RLPList if l.items.size == 5 =>
        for
          _ <- l.items(1) match
            case RLPValue(v) if v.length == 1 && v(0) == Version1.toByte => Right(())
            case _ => Left("blob sidecar wrapper version: not the byte 0x01")
          b <- items(l.items(2), "blobs")
          c <- items(l.items(3), "commitments")
          p <- items(l.items(4), "proofs")
        yield BlobSidecar(Version1, b, c, p)
      case _ => Left("not a blob transaction network wrapper")
