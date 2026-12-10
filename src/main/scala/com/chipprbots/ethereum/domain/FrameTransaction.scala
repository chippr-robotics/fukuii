package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.CanonicalInt
import com.chipprbots.ethereum.rlp.RLPEncodeable
import com.chipprbots.ethereum.rlp.RLPException
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.utils.ByteUtils

/** One frame of an EIP-8141 frame transaction: `[mode, flags, target, [execution, state], value, data]`.
  *
  * Pinned text: EIP-8141 at EIPs PR-12714 @ 75fa26cc (bogota-devnet-3). `mode` and `flags` are kept as decoded (any
  * uint64); which values are valid is a validity rule ([[FrameTransaction.staticViolation]]), not a shape rule. They
  * hold the uint64's 64-bit pattern, so a value of 2^63 or more is a negative `Long`: read them as unsigned
  * ([[Frame.unsigned]]) wherever the number itself matters (encoding, FRAMEPARAM, messages), so an invalid transaction
  * still re-encodes, and hashes, byte-exactly.
  */
final case class Frame(
    mode: Long,
    flags: Long,
    target: Option[Address],
    executionLimit: BigInt,
    stateLimit: BigInt,
    value: BigInt,
    data: ByteString
):
  def isProof: Boolean = mode == Frame.ModeProof
  def approveScope: Long = flags & Frame.ApproveScopeMask
  def isAtomicBatch: Boolean = (flags & Frame.AtomicBatchFlag) != 0
  def commitsProof: Boolean = (flags & Frame.ProofCommitFlag) != 0

  /** `target`, or `tx.sender` when it is null. */
  def resolvedTarget(sender: Address): Address = target.getOrElse(sender)

object Frame:

  /** The uint64 a `mode` or `flags` field holds: its 64 bits read as unsigned. */
  def unsigned(v: Long): BigInt = BigInt(java.lang.Long.toUnsignedString(v))
  // ── Modes (EIP-8141 "Mode"; PROOF moved to 3 at 75fa26cc, EELS#4125) ──
  val ModeDefault: Long = 0
  val ModeVerify: Long = 1
  val ModeSender: Long = 2
  val ModeProof: Long = 3

  /** EIP-7906 `ASSERT`, mode 4 at 75fa26cc. Valid only while EIP-7906 is active (spec 033 FR-003); fukuii implements no
    * ASSERT semantics, so with the flag off (always, for now) mode 4 is invalid like any unknown mode.
    */
  val ModeAssert: Long = 4

  // ── Flags ──
  val ApproveScopeMask: Long = 0x3
  val AtomicBatchFlag: Long = 0x4
  val ProofCommitFlag: Long = 0x8

  // ── APPROVE scopes ──
  val ApproveNone: Long = 0x0
  val ApprovePayment: Long = 0x1
  val ApproveExecution: Long = 0x2
  val ApproveExecutionAndPayment: Long = 0x3

/** EIP-8141's nonce field, with the seam spec 033 FR-004 names: EIP-8250 replaces `nonce` with `nonce_keys, nonce_seq`
  * at the same position (EIP-8250 @ 75fa26cc, "Transaction payload"). The keyed form decodes and re-encodes
  * byte-exactly, and is invalid until EIP-8250 is active, which fukuii does not implement yet.
  */
enum FrameNonce:
  /** `nonce`: the sender's account nonce. */
  case Account(nonce: BigInt)

  /** EIP-8250 `[nonce_keys], nonce_seq`. */
  case Keyed(keys: Vector[BigInt], seq: BigInt)

  def sequence: BigInt = this match
    case Account(n)   => n
    case Keyed(_, sq) => sq

/** The rules of [[FrameTransaction]], mixed into its companion (the case class lives in Transaction.scala because
  * `TypedTransaction` is sealed).
  */
trait FrameTransactionRules:

  val Type: Byte = 0x06

  // ── EIP-8141 constants ──
  val IntrinsicCost: BigInt = 12000
  val PerFrameCost: BigInt = 475
  val EntryPoint: Address = Address(0xaa)
  val ExpiryVerifier: Address = Address("0x81413f0cF12e9b6a49B1D0439E081c577D57FfFf")
  val ExpiryDataLength: Int = 8
  val MaxFrames: Int = 64

  /** Protocol verifiers (provisional devnet addresses at 75fa26cc). */
  val Secp256k1Verifier: Address = Address(0x81a1)
  val P256Verifier: Address = Address(0x81a2)
  val LeanSphincsVerifier: Address = Address(0x81a3)
  val ProtocolVerifiers: Set[Address] = Set(Secp256k1Verifier, P256Verifier, LeanSphincsVerifier)

  // ── Referenced from other EIPs (EIP-8141 "Constants") ──
  val TxMaxGasLimit: BigInt = 16777216 // EIP-7825
  val TxValueCost: BigInt = 6000 // EIP-2780
  val Cpsb: BigInt = 1530 // EIP-8037
  val StateBytesPerNewAccount: BigInt = 120 // EIP-8037
  val StandardTokenCost: BigInt = 4 // EIP-7976
  val TotalCostFloorPerToken: BigInt = 16 // EIP-7976
  val GasPerBlob: BigInt = 131072 // EIP-4844
  val NewAccountStateGas: BigInt = StateBytesPerNewAccount * Cpsb

  private val Uint64Limit: BigInt = BigInt(2).pow(64)
  private val ZeroWord: ByteString = ByteString(new Array[Byte](32))

  // ── Gas that depends on the transaction alone (EIP-8141 "Gas Accounting") ──

  def tokensIn(data: ByteString): BigInt =
    val zeros = data.count(_ == 0)
    BigInt(zeros) + BigInt(data.length - zeros) * 4

  def floorTokensIn(data: ByteString): BigInt = BigInt(data.length) * 4

  def frameDataTokens(f: Frame): BigInt =
    if f.isProof then tokensIn(f.data.take(64)) + floorTokensIn(f.data.drop(64)) else tokensIn(f.data)

  def valueCost(tx: FrameTransaction, f: Frame): BigInt =
    if f.value > 0 && f.target.exists(_ != tx.sender) then TxValueCost else 0

  def intrinsicGas(tx: FrameTransaction): BigInt =
    IntrinsicCost + BigInt(tx.frames.size) * PerFrameCost +
      tx.frames.map(f => StandardTokenCost * frameDataTokens(f)).sum + tx.frames.map(valueCost(tx, _)).sum

  def totalExecutionLimit(tx: FrameTransaction): BigInt = tx.frames.map(_.executionLimit).sum
  def totalStateLimit(tx: FrameTransaction): BigInt = tx.frames.map(_.stateLimit).sum

  def standardGasLimit(tx: FrameTransaction): BigInt =
    intrinsicGas(tx) + totalExecutionLimit(tx) + totalStateLimit(tx)

  def calldataFloorGas(tx: FrameTransaction): BigInt =
    IntrinsicCost + BigInt(tx.frames.size) * PerFrameCost + tx.frames.map(valueCost(tx, _)).sum +
      TotalCostFloorPerToken * tx.frames.map(f => floorTokensIn(f.data)).sum

  def maxGas(tx: FrameTransaction): BigInt =
    standardGasLimit(tx).max(calldataFloorGas(tx) + totalStateLimit(tx))

  /** EIP-8141 "Block-level gas accounting": the transaction's worst case in the execution dimension. */
  def executionReservation(tx: FrameTransaction): BigInt =
    (intrinsicGas(tx) + totalExecutionLimit(tx)).max(calldataFloorGas(tx))

  // ── Fee budget (EIP-8141 "Fee budget") ──

  def blobGas(tx: FrameTransaction): BigInt = BigInt(tx.blobVersionedHashes.size) * GasPerBlob

  def requiredMaxFee(tx: FrameTransaction, baseFee: BigInt, blobBaseFee: BigInt): BigInt =
    maxGas(tx) * baseFee + blobGas(tx) * blobBaseFee

  /** `max_priority_fee`: the largest tip the budget allows. Meaningful only when `max_fee >= required_max_fee`. */
  def maxPriorityFee(tx: FrameTransaction, baseFee: BigInt, blobBaseFee: BigInt): BigInt =
    (tx.maxPriorityFeePerGas * maxGas(tx)).min(tx.maxFee - requiredMaxFee(tx, baseFee, blobBaseFee))

  /** `max_cost`, collected from the payer on payment approval. */
  def maxCost(tx: FrameTransaction, baseFee: BigInt, blobBaseFee: BigInt): BigInt =
    requiredMaxFee(tx, baseFee, blobBaseFee) + maxPriorityFee(tx, baseFee, blobBaseFee)

  /** What `GASPRICE` returns: `base_fee_per_gas + max_priority_fee // max_gas`. */
  def gasPriceAt(tx: FrameTransaction, baseFee: BigInt, blobBaseFee: BigInt): BigInt =
    val g = maxGas(tx)
    baseFee + (if g == 0 then BigInt(0) else maxPriorityFee(tx, baseFee, blobBaseFee).max(0) / g)

  // ── Static constraints (EIP-8141 "Constraints", "Expiry Verifier Frame") ──

  /** "Expiry Verifier Frame": a VERIFY frame whose `frame.target` is `EXPIRY_VERIFIER`. The frame's own `target` field,
    * not the resolved target (go-ethereum `Frame.IsExpiryVerifier` reads it the same way).
    */
  def isExpiryVerifierFrame(f: Frame): Boolean = f.mode == Frame.ModeVerify && f.target.contains(ExpiryVerifier)

  /** An expiry verifier frame is invalid unless `flags == 0`, `value == 0`, `limits.state == 0` and `len(data) ==
    * EXPIRY_DATA_LENGTH`.
    */
  private def expiryViolation(i: Int, f: Frame): Option[String] =
    if f.flags != 0 then Some(s"frame $i: expiry verifier frame with flags")
    else if f.value != 0 then Some(s"frame $i: expiry verifier frame with value")
    else if f.stateLimit != 0 then Some(s"frame $i: expiry verifier frame with state gas")
    else if f.data.length != ExpiryDataLength then
      Some(s"frame $i: expiry verifier frame data is ${f.data.length} bytes, not $ExpiryDataLength")
    else None

  /** The first static constraint the transaction breaks, or `None`. `eip7906` admits mode 4 (spec 033 FR-003);
    * `eip8250` admits the keyed nonce form (spec 033 FR-004). Both are false until spec 033 implements them.
    */
  def staticViolation(tx: FrameTransaction, eip7906: Boolean, eip8250: Boolean): Option[String] =
    val modes = Set(Frame.ModeDefault, Frame.ModeVerify, Frame.ModeSender, Frame.ModeProof) ++
      Option.when(eip7906)(Frame.ModeAssert)
    val frames = tx.frames
    def frameViolation(i: Int, f: Frame, totalSoFar: BigInt): Option[String] =
      if !modes.contains(f.mode) then Some(s"frame $i: unknown mode ${Frame.unsigned(f.mode)}")
      else if f.value >= BigInt(2).pow(256) then Some(s"frame $i: value out of range")
      else if f.mode != Frame.ModeSender && f.value != 0 then Some(s"frame $i: value outside a SENDER frame")
      else if totalSoFar >= Uint64Limit then Some(s"frame $i: total frame gas exceeds 2^64")
      else if f.isProof && i > 0 && frames(i - 1).mode != Frame.ModeProof then
        Some(s"frame $i: PROOF frame after a non-PROOF frame")
      else if f.isProof && (f.flags & ~Frame.ProofCommitFlag) != 0 then Some(s"frame $i: invalid PROOF flags")
      else if f.isProof && f.stateLimit != 0 then Some(s"frame $i: PROOF frame with state gas")
      else if f.isProof && (f.data.length < 64 || f.data.take(32) == ZeroWord) then
        Some(s"frame $i: PROOF data without a non-zero key and a message")
      else if f.isProof && f.commitsProof && f.data.slice(32, 64) == ZeroWord then
        Some(s"frame $i: committed proof over the signature hash")
      else if !f.isProof && (f.flags & ~(Frame.ApproveScopeMask | Frame.AtomicBatchFlag)) != 0 then
        Some(s"frame $i: reserved flag bits")
      else if (f.flags & Frame.ApproveExecution) != 0 && f.target.exists(_ != tx.sender) then
        Some(s"frame $i: execution approval for a target other than the sender")
      else if f.isAtomicBatch && (f.mode == Frame.ModeVerify || i + 1 >= frames.size ||
          frames(i + 1).mode == Frame.ModeVerify)
      then Some(s"frame $i: invalid atomic batch")
      else if (f.isAtomicBatch || (i > 0 && frames(i - 1).isAtomicBatch)) && f.approveScope != 0 then
        Some(s"frame $i: approval scope inside an atomic batch")
      else if isExpiryVerifierFrame(f) then expiryViolation(i, f)
      else None

    val nonceViolation = tx.frameNonce match
      case FrameNonce.Account(n) => Option.when(n >= Uint64Limit - 1)("nonce must be below 2^64 - 1")
      case FrameNonce.Keyed(_, _) =>
        Option.unless(eip8250)("keyed nonces (EIP-8250) are not active")

    lazy val framesViolation =
      frames.indices
        .foldLeft((BigInt(0), Option.empty[String])) { case ((total, found), i) =>
          if found.isDefined then (total, found)
          else
            val t = total + frames(i).executionLimit + frames(i).stateLimit
            (t, frameViolation(i, frames(i), t))
        }
        ._2

    if tx.chainId >= BigInt(2).pow(256) then Some("chain id out of range")
    else if tx.maxFee >= BigInt(2).pow(256) || tx.maxPriorityFeePerGas >= BigInt(2).pow(256) then
      Some("fee out of range")
    else if frames.isEmpty || frames.size > MaxFrames then Some(s"frame count ${frames.size} not in 1..$MaxFrames")
    else if tx.blobVersionedHashes.exists(h => h.value.head != 0x01) then Some("blob versioned hash version")
    else
      nonceViolation
        .orElse(framesViolation)
        .orElse(
          Option.when(frames.count(isExpiryVerifierFrame) > 1)("more than one expiry verifier frame")
        )
        .orElse(
          Option.when(executionReservation(tx) > TxMaxGasLimit)(
            s"intrinsic and execution gas ${executionReservation(tx)} exceed TX_MAX_GAS_LIMIT"
          )
        )

  // ── RLP ──

  private def int(v: BigInt): RLPValue = RLPValue(ByteUtils.bigIntToUnsignedByteArray(v))

  private def addressOrEmpty(a: Option[Address]): RLPValue = RLPValue(a.map(_.toArray).getOrElse(Array.emptyByteArray))

  private def frameItem(f: Frame, data: RLPEncodeable): RLPList =
    RLPList(
      int(Frame.unsigned(f.mode)),
      int(Frame.unsigned(f.flags)),
      addressOrEmpty(f.target),
      RLPList(int(f.executionLimit), int(f.stateLimit)),
      int(f.value),
      data
    )

  private def nonceItems(n: FrameNonce): Seq[RLPEncodeable] = n match
    case FrameNonce.Account(nonce)   => Seq(int(nonce))
    case FrameNonce.Keyed(keys, seq) => Seq(RLPList(keys.map(int)*), int(seq))

  private def payloadWith(tx: FrameTransaction, frameItems: Seq[RLPEncodeable]): RLPList =
    RLPList(
      (Seq(int(tx.chainId)) ++ nonceItems(tx.frameNonce) ++ Seq(
        RLPValue(tx.sender.toArray),
        RLPList(frameItems*),
        RLPList(int(tx.maxFee), int(tx.maxPriorityFeePerGas)),
        RLPList(tx.blobVersionedHashes.map(h => RLPValue(h.toArray))*)
      ))*
    )

  /** The EIP-2718 payload, `rlp([chain_id, nonce, sender, frames, fees, blob_versioned_hashes])`. */
  def payload(tx: FrameTransaction): RLPList =
    payloadWith(tx, tx.frames.map(f => frameItem(f, RLPValue(f.data.toArray))))

  /** `type || rlp(payload)`: what the transaction trie and a block body hold. */
  def encode(tx: FrameTransaction): Array[Byte] = Type +: rlp.encode(payload(tx))

  /** `compute_sig_hash(tx)`: each proof elided to `[claim, len(proof)]`, or `[claim, len(proof), keccak(proof)]` for a
    * frame with `PROOF_COMMIT_FLAG`.
    */
  def signatureHash(tx: FrameTransaction): ByteString = ByteString(kec256(signingPreimage(tx)))

  /** `0x06 || rlp(payload with each proof elided)`, the bytes [[signatureHash]] hashes. */
  def signingPreimage(tx: FrameTransaction): Array[Byte] =
    val elided = tx.frames.map { f =>
      if !f.isProof then frameItem(f, RLPValue(f.data.toArray))
      else
        val claim = f.data.take(64)
        val proof = f.data.drop(64)
        val parts = Seq(RLPValue(claim.toArray), int(BigInt(proof.length))) ++
          Option.when(f.commitsProof)(RLPValue(kec256(proof.toArray)))
        frameItem(f, RLPList(parts*))
    }
    Type +: rlp.encode(payloadWith(tx, elided))

  /** One 32-byte digest per proof frame, in frame order. */
  def proofDigests(tx: FrameTransaction): Vector[ByteString] =
    tx.frames.filter(_.isProof).map(f => ByteString(kec256(f.data.drop(64).toArray)))

  def witnessHash(tx: FrameTransaction): ByteString = ByteString(kec256(proofDigests(tx).flatMap(_.toArray).toArray))

  /** `compute_tx_hash(tx) = keccak(0x06 || rlp([sig_hash, witness_hash]))`: the identifying hash. */
  def transactionHash(tx: FrameTransaction): ByteString =
    ByteString(
      kec256(Type +: rlp.encode(RLPList(RLPValue(signatureHash(tx).toArray), RLPValue(witnessHash(tx).toArray))))
    )

  private def canon(item: RLPEncodeable, field: String, maxBytes: Int): BigInt =
    CanonicalInt.decode(item, s"frame transaction $field", maxBytes)

  private def fail(field: String, why: String, item: RLPEncodeable): Nothing =
    RLPException.decodeError(s"frame transaction $field", why, List(item))

  private def address(item: RLPEncodeable, field: String): Address = item match
    case RLPValue(b) if b.length == Address.Length => Address(b)
    case other                                     => fail(field, "must be 20 bytes", other)

  private def decodeFrame(item: RLPEncodeable): Frame = item match
    case RLPList(mode, flags, target, RLPList(exec, state), value, RLPValue(data)) =>
      Frame(
        canon(mode, "frame mode", CanonicalInt.Uint64Bytes).toLong,
        canon(flags, "frame flags", CanonicalInt.Uint64Bytes).toLong,
        target match
          case RLPValue(b) if b.isEmpty => None
          case other                    => Some(address(other, "frame target"))
        ,
        canon(exec, "execution limit", CanonicalInt.Uint64Bytes),
        canon(state, "state limit", CanonicalInt.Uint64Bytes),
        canon(value, "frame value", CanonicalInt.Uint256Bytes),
        ByteString(data)
      )
    case other => fail("frame", "must be [mode, flags, target, [execution, state], value, data]", other)

  /** Decode the payload. Shapes only; validity is [[staticViolation]]. */
  def decode(payloadItem: RLPEncodeable): FrameTransaction =
    def rest(chainId: RLPEncodeable, nonce: FrameNonce, tail: Seq[RLPEncodeable]): FrameTransaction = tail match
      case Seq(sender, frames: RLPList, RLPList(maxFee, maxPrio), blobs: RLPList) =>
        FrameTransaction(
          canon(chainId, "chain id", CanonicalInt.Uint256Bytes),
          nonce,
          address(sender, "sender"),
          frames.items.map(decodeFrame).toVector,
          canon(maxFee, "max fee", CanonicalInt.Uint256Bytes),
          canon(maxPrio, "max priority fee", CanonicalInt.Uint256Bytes),
          blobs.items.map {
            case RLPValue(b) if b.length == 32 => BlobVersionedHash(ByteString(b))
            case other                         => fail("blob versioned hash", "must be 32 bytes", other)
          }.toList
        )
      case _ => fail("payload", "must be [chain_id, nonce, sender, frames, fees, blob_versioned_hashes]", payloadItem)

    payloadItem match
      case l: RLPList if l.items.size == 6 && l.items(1).isInstanceOf[RLPValue] =>
        rest(l.items.head, FrameNonce.Account(canon(l.items(1), "nonce", CanonicalInt.Uint64Bytes)), l.items.drop(2))
      case l: RLPList if l.items.size == 7 && l.items(1).isInstanceOf[RLPList] =>
        val keys = l.items(1).asInstanceOf[RLPList].items.map(canon(_, "nonce key", CanonicalInt.Uint256Bytes))
        val seq = canon(l.items(2), "nonce_seq", CanonicalInt.Uint64Bytes)
        rest(l.items.head, FrameNonce.Keyed(keys.toVector, seq), l.items.drop(3))
      case other => fail("payload", "unexpected shape", other)
