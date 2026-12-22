package com.chipprbots.ethereum.domain

import java.nio.ByteBuffer

import org.apache.pekko.util.ByteString

import org.bouncycastle.crypto.digests.SHAKEDigest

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
  * Pinned text: EIP-8141 @ 2a8d5a46 (hegota-devnet-0; spec 033 FR-018). `mode` and `flags` are kept as decoded (any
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

  /** EIP-7906 `ASSERT`, mode 4 at 2a8d5a46 (as at 75fa26cc). Valid only while EIP-7906 is active (spec 033 FR-003);
    * fukuii implements no ASSERT semantics, so with the flag off (always, for now) mode 4 is invalid like any unknown
    * mode.
    */
  val ModeAssert: Long = 4

  // ── Flags ──
  val ApproveScopeMask: Long = 0x3
  val AtomicBatchFlag: Long = 0x4

  // ── APPROVE scopes ──
  val ApproveNone: Long = 0x0
  val ApprovePayment: Long = 0x1
  val ApproveExecution: Long = 0x2
  val ApproveExecutionAndPayment: Long = 0x3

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

  /** `ELIDED_FLAG`: marks a proof frame whose proof is elided, in the signature hash's preimage only. */
  val ElidedFlag: BigInt = 0x40

  /** "Default code", set-delegate operation (EIP-7851's ECDSA-disabled delegation for a sender without code): a SENDER
    * frame at the sender whose data starts with `keccak256("setDelegate(address)")[0:4]`, and is exactly the selector
    * and a 20-byte delegate.
    */
  val SetDelegateSelector: ByteString = ByteString(0xca.toByte, 0x5e.toByte, 0xb5.toByte, 0xe1.toByte)
  val SetDelegateDataLength: Int = 24

  /** Protocol verifiers (provisional devnet addresses at 2a8d5a46). `P256_VERIFIER` (0x81a2) was removed at this pin:
    * 0x81a2 is an ordinary address again.
    */
  val Secp256k1Verifier: Address = Address(0x81a1)
  val LeanSphincsVerifier: Address = Address(0x81a3)
  val ProtocolVerifiers: Set[Address] = Set(Secp256k1Verifier, LeanSphincsVerifier)

  // ── Referenced from other EIPs (EIP-8141 "Constants") ──
  val TxMaxGasLimit: BigInt = 16777216 // EIP-7825
  val TxMaxTotalGasLimit: BigInt = BigInt(2).pow(32) - 1 // EIP-8037, on `max_gas`
  val TxValueCost: BigInt = 6000 // EIP-2780
  val Cpsb: BigInt = 1530 // EIP-8037
  val StateBytesPerNewAccount: BigInt = 120 // EIP-8037
  val StandardTokenCost: BigInt = 4 // EIP-7976
  val TotalCostFloorPerToken: BigInt = 16 // EIP-7976
  val FloorGasPerByte: BigInt = 4 * TotalCostFloorPerToken // EIP-8141 `FLOOR_GAS_PER_BYTE` (64)
  val ProofFloorGasPerByte: BigInt = 48 // EIP-8141 `PROOF_FLOOR_GAS_PER_BYTE`, tests-hegota-devnet@v1.0.0
  val GasPerBlob: BigInt = 131072 // EIP-4844
  val NewAccountStateGas: BigInt = StateBytesPerNewAccount * Cpsb

  private val Uint64Limit: BigInt = BigInt(2).pow(64)

  /** Both fee fields fit 128 bits, so no fee product overflows 256 (`validate_frame_transaction`). */
  private val FeeLimit: BigInt = BigInt(2).pow(128)

  // ── Claims (EIP-8141 @ e20631d9 "Proof Frames"; EIPs PR-12931) ──

  /** The two bytes `k || m` that lead a claim: the lengths of its `key` and of its `msg`. */
  val ClaimLengthsSize: Int = 2

  /** The bounds, inclusive, of `k` and of `m`. */
  val MinClaimFieldLength: Int = 32
  val MaxClaimFieldLength: Int = 64

  /** The bounds, inclusive, of an encoded claim `k || m || key || msg`: 66 and 130 bytes. */
  val MinClaimLength: Int = ClaimLengthsSize + 2 * MinClaimFieldLength
  val MaxClaimLength: Int = ClaimLengthsSize + 2 * MaxClaimFieldLength

  /** `claim_length(data)`: the length of the claim leading a proof frame's `data`, or why `data` holds none. A claim is
    * `k (1) || m (1) || key (k) || msg (m)` with `k` and `m` from 32 to 64 inclusive and a `key` that is not all zero
    * bytes; `data` may be longer (the rest is the proof). Total: an invalid `data` is a `Left`, never an exception,
    * since a peer's invalid transaction is hashed before its static constraints are checked.
    */
  def claimLengthOrError(data: ByteString): Either[String, Int] =
    if data.length < ClaimLengthsSize then Left("PROOF data shorter than the claim lengths")
    else
      val k = data(0) & 0xff
      val m = data(1) & 0xff
      val end = ClaimLengthsSize + k + m
      if k < MinClaimFieldLength || k > MaxClaimFieldLength then Left(s"claim key length $k not in 32..64")
      else if m < MinClaimFieldLength || m > MaxClaimFieldLength then Left(s"claim message length $m not in 32..64")
      else if data.length < end then Left(s"PROOF data of ${data.length} bytes shorter than its $end-byte claim")
      else if data.slice(ClaimLengthsSize, ClaimLengthsSize + k).forall(_ == 0) then Left("claim key is zero")
      else Right(end)

  /** `claim_length(data)`, `None` where it fails. */
  def claimLength(data: ByteString): Option[Int] = claimLengthOrError(data).toOption

  /** Where a proof frame's claim ends and its proof begins. A frame whose data holds no claim makes the transaction
    * invalid ([[staticViolation]]); it is still hashed and priced, as if all its data were the claim and its proof
    * empty, so an invalid transaction keeps a deterministic identity. No valid transaction reaches the fallback.
    */
  private def proofStart(data: ByteString): Int = claimLength(data).getOrElse(data.length)

  /** `k || m || key || msg`: the encoded claim of `key` and `msg` (execution-specs `encode_claim`). */
  def encodeClaim(key: ByteString, msg: ByteString): ByteString =
    require(
      key.length >= MinClaimFieldLength && key.length <= MaxClaimFieldLength &&
        msg.length >= MinClaimFieldLength && msg.length <= MaxClaimFieldLength,
      s"claim field lengths ${key.length}, ${msg.length} not in 32..64"
    )
    ByteString(key.length.toByte, msg.length.toByte) ++ key ++ msg

  /** An address as a claim `key`: left-padded to 32 bytes. */
  def addressKey(a: Address): ByteString = ByteString(new Array[Byte](12)) ++ a.bytes

  /** `resolve_claim(data, sig_hash_40)`: the claim leading `data`, both length bytes kept, with a `msg` of exactly 32
    * or 40 zero bytes replaced by that many leading bytes of the 40-byte signature hash. Every other `msg` is literal,
    * an all-zero one of another length included. `None` when `data` holds no claim. The resolved claim has the length
    * of the encoded one, so the proof is `data.drop(resolved.length)`.
    */
  def resolveClaim(data: ByteString, sigHash40: ByteString): Option[ByteString] =
    claimLength(data).map { end =>
      val msgStart = ClaimLengthsSize + (data(0) & 0xff)
      val m = data(1) & 0xff
      if (m == 32 || m == 40) && data.slice(msgStart, end).forall(_ == 0) then data.take(msgStart) ++ sigHash40.take(m)
      else data.take(end)
    }

  // ── Gas that depends on the transaction alone (EIP-8141 "Gas Accounting") ──

  def tokensIn(data: ByteString): BigInt =
    val zeros = data.count(_ == 0)
    BigInt(zeros) + BigInt(data.length - zeros) * 4

  def floorTokensIn(data: ByteString): BigInt = BigInt(data.length) * 4

  /** EIP-8141 @ e20631d9 `frame_data_tokens`: a proof frame's claim at the weighted rate, its proof (which the
    * signature hash commits to by length only) as if all non-zero.
    */
  def frameDataTokens(f: Frame): BigInt =
    if f.isProof then
      val end = proofStart(f.data)
      tokensIn(f.data.take(end)) + floorTokensIn(f.data.drop(end))
    else tokensIn(f.data)

  def valueCost(tx: FrameTransaction, f: Frame): BigInt =
    if f.value > 0 && f.target.exists(_ != tx.sender) then TxValueCost else 0

  def intrinsicGas(tx: FrameTransaction): BigInt =
    IntrinsicCost + BigInt(tx.frames.size) * PerFrameCost +
      tx.frames.map(f => StandardTokenCost * frameDataTokens(f)).sum + tx.frames.map(valueCost(tx, _)).sum

  def totalExecutionLimit(tx: FrameTransaction): BigInt = tx.frames.map(_.executionLimit).sum
  def totalStateLimit(tx: FrameTransaction): BigInt = tx.frames.map(_.stateLimit).sum

  def standardGasLimit(tx: FrameTransaction): BigInt =
    intrinsicGas(tx) + totalExecutionLimit(tx) + totalStateLimit(tx)

  /** `len(rlp(frame))`: the frame as the payload encodes it, proof bytes included. */
  def encodedFrameLength(f: Frame): Int = rlp.encode(frameItem(f, RLPValue(f.data.toArray))).length

  /** The verifiers whose proofs the floor prices at [[ProofFloorGasPerByte]]. Named, not [[ProtocolVerifiers]]: "A
    * protocol verifier added later is not priced this way unless the proposal adding it says so" (execution-specs).
    */
  private val ProofFloorVerifiers: Set[Address] = Set(Secp256k1Verifier, LeanSphincsVerifier)

  /** The proof bytes of `f` that the floor prices at [[ProofFloorGasPerByte]]: those of a proof frame that targets one
    * of [[ProofFloorVerifiers]], each of which accepts only a valid proof of one length, so they cannot carry arbitrary
    * data.
    */
  private def protocolProofLength(f: Frame): Int =
    if f.isProof && f.target.exists(ProofFloorVerifiers.contains) then f.data.length - proofStart(f.data) else 0

  /** EIP-8141 "Gas Accounting" as execution-specs `calculate_frame_transaction_intrinsic_cost` has it at
    * tests-hegota-devnet@v1.0.0: every byte of every encoded frame costs [[FloorGasPerByte]], except the proof bytes
    * sent to a protocol verifier, which cost [[ProofFloorGasPerByte]]. The per-frame and value costs stay out of it.
    */
  def calldataFloorGas(tx: FrameTransaction): BigInt =
    val proofBytes = tx.frames.map(f => BigInt(protocolProofLength(f))).sum
    val otherBytes = tx.frames.map(f => BigInt(encodedFrameLength(f))).sum - proofBytes
    IntrinsicCost + FloorGasPerByte * otherBytes + ProofFloorGasPerByte * proofBytes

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

  /** The first static constraint the transaction breaks, or `None`. `eip7906` admits mode 4 (spec 033 FR-003); it is
    * false on every config.
    */
  def staticViolation(tx: FrameTransaction, eip7906: Boolean): Option[String] =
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
      else if f.isProof && f.flags != 0 then Some(s"frame $i: invalid PROOF flags")
      else if f.isProof && f.stateLimit != 0 then Some(s"frame $i: PROOF frame with state gas")
      else if f.isProof && claimLength(f.data).isEmpty then
        claimLengthOrError(f.data).left.toOption.map(why => s"frame $i: $why")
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

    // EIP-8141 "Constraints" @ 2a8d5a46: `nonce_keys == []` (reserved for EIP-8250), then the nonce bound. Same order as
    // execution-specs `validate_frame_transaction`.
    val nonceViolation =
      if tx.nonceKeys.nonEmpty then Some("nonce keys must be empty")
      else Option.when(tx.nonce >= Uint64Limit - 1)("nonce must be below 2^64 - 1")

    lazy val framesViolation =
      frames.indices
        .foldLeft((BigInt(0), Option.empty[String])) { case ((total, found), i) =>
          if found.isDefined then (total, found)
          else
            val t = total + frames(i).executionLimit + frames(i).stateLimit
            (t, frameViolation(i, frames(i), t))
        }
        ._2

    // Computed once: each scans the calldata and encodes every frame.
    lazy val reservation = executionReservation(tx)

    if tx.chainId >= BigInt(2).pow(256) then Some("chain id out of range")
    else if tx.maxFee >= FeeLimit || tx.maxPriorityFeePerGas >= FeeLimit then Some("fee out of range")
    else if frames.isEmpty || frames.size > MaxFrames then Some(s"frame count ${frames.size} not in 1..$MaxFrames")
    else if tx.blobVersionedHashes.exists(h => h.value.head != 0x01) then Some("blob versioned hash version")
    else
      nonceViolation
        .orElse(framesViolation)
        .orElse(
          Option.when(frames.count(isExpiryVerifierFrame) > 1)("more than one expiry verifier frame")
        )
        .orElse(
          Option.when(reservation > TxMaxGasLimit)(
            s"intrinsic and execution gas $reservation exceed TX_MAX_GAS_LIMIT"
          )
        )
        .orElse {
          val total = reservation + totalStateLimit(tx) // maxGas(tx)
          Option.when(total > TxMaxTotalGasLimit)(s"max gas $total exceeds TX_MAX_TOTAL_GAS_LIMIT")
        }

  // ── RLP ──

  private def int(v: BigInt): RLPValue = RLPValue(ByteUtils.bigIntToUnsignedByteArray(v))

  private def addressOrEmpty(a: Option[Address]): RLPValue = RLPValue(a.map(_.toArray).getOrElse(Array.emptyByteArray))

  private def frameItem(f: Frame, data: RLPEncodeable, extraFlags: BigInt = 0): RLPList =
    RLPList(
      int(Frame.unsigned(f.mode)),
      int(Frame.unsigned(f.flags) | extraFlags),
      addressOrEmpty(f.target),
      RLPList(int(f.executionLimit), int(f.stateLimit)),
      int(f.value),
      data
    )

  private def payloadWith(tx: FrameTransaction, frameItems: Seq[RLPEncodeable]): RLPList =
    RLPList(
      int(tx.chainId),
      RLPList(tx.nonceKeys.map(int)*),
      int(tx.nonce),
      RLPValue(tx.sender.toArray),
      RLPList(frameItems*),
      RLPList(int(tx.maxFee), int(tx.maxPriorityFeePerGas)),
      RLPList(tx.blobVersionedHashes.map(h => RLPValue(h.toArray))*)
    )

  /** The EIP-2718 payload, `rlp([chain_id, nonce_keys, nonce, sender, frames, fees, blob_versioned_hashes])`. */
  def payload(tx: FrameTransaction): RLPList =
    payloadWith(tx, tx.frames.map(f => frameItem(f, RLPValue(f.data.toArray))))

  /** `type || rlp(payload)`: what the transaction trie and a block body hold. */
  def encode(tx: FrameTransaction): Array[Byte] = Type +: rlp.encode(payload(tx))

  /** `compute_sig_hash(tx)`: the canonical 32-byte signature hash, the first 32 bytes of [[signatureHash40]]. */
  def signatureHash(tx: FrameTransaction): ByteString = signatureHash40(tx).take(32)

  /** `compute_sig_hash_40(tx) = shake256(0x06 || rlp(elided), 40)` (EIP-8141 @ e20631d9 "Signature Hash", EIPs
    * PR-12954): the first 40 bytes of the FIPS 202 SHAKE256 output of [[signingPreimage]], a 320-bit output. Its first
    * 32 bytes are [[signatureHash]], and are not `keccak256(preimage)`. A zero `msg` of 32 or 40 bytes stands for its
    * prefix of that length ([[resolveClaim]]).
    */
  def signatureHash40(tx: FrameTransaction): ByteString = ByteString(shake256(signingPreimage(tx), 40))

  /** `shake256(data, n)`: the first `n` bytes of the SHAKE256 output of `data` (FIPS 202, the 256-bit security
    * instance; BouncyCastle's `SHAKEDigest(256)`, whose `doFinal(out, off, n)` squeezes exactly `n` bytes).
    */
  private def shake256(data: Array[Byte], n: Int): Array[Byte] =
    val d = new SHAKEDigest(256)
    d.update(data, 0, data.length)
    val out = new Array[Byte](n)
    d.doFinal(out, 0, n)
    out

  private def carriesElidedFlag(f: Frame): Boolean = f.isProof && (f.flags & ElidedFlag.toLong) != 0

  /** Whether a proof frame of `tx` carries [[ElidedFlag]]. Such a transaction is invalid, but it can have the hash of a
    * valid one, which must not be refused by that hash.
    */
  def hasElidedProof(tx: FrameTransaction): Boolean = tx.frames.exists(carriesElidedFlag)

  /** `0x06 || rlp(payload with each proof elided)`, the bytes [[signatureHash40]] hashes, as execution-specs
    * `compute_frame_signature_hash_40` has it at tests-hegota-devnet@v1.0.0. A proof frame's data becomes `claim ||
    * u32be(len(proof))`, the claim as encoded (both length bytes, before any message is resolved), and its flags gain
    * [[ElidedFlag]], which no valid frame carries: a preimage with an elided proof never encodes a valid transaction. A
    * proof frame that already carries the flag (an invalid transaction) is hashed as it is, so it does not share the
    * hash of the valid transaction it differs from by the flag alone; the vector `mixed-stripped`, an elided form
    * itself, hashes to its complete form's hash.
    */
  def signingPreimage(tx: FrameTransaction): Array[Byte] =
    val elided = tx.frames.map { f =>
      if !f.isProof || carriesElidedFlag(f) then frameItem(f, RLPValue(f.data.toArray))
      else
        val end = proofStart(f.data)
        val proofLength = ByteBuffer.allocate(4).putInt(f.data.length - end).array
        frameItem(f, RLPValue(f.data.take(end).toArray ++ proofLength), extraFlags = ElidedFlag)
    }
    Type +: rlp.encode(payloadWith(tx, elided))

  /** A proof frame's claim as the frame loop records it: its verifier (the resolved target, left-padded to a word) and
    * its claim as [[resolveClaim]] returns it, both length bytes included. `HASCLAIM` compares the claim byte for byte.
    */
  type Claim = (UInt256, ByteString)

  /** The claims of `tx`'s proof frames ("Proof Frames"). A valid transaction proves every one, and proof frames lead,
    * so the set is fixed before any other frame runs. A proof frame without a claim (an invalid transaction) adds none.
    */
  def proofClaims(tx: FrameTransaction, sigHash40: ByteString): Set[Claim] =
    tx.frames.iterator
      .filter(_.isProof)
      .flatMap(f => resolveClaim(f.data, sigHash40).map(c => (f.resolvedTarget(tx.sender).toUInt256, c)))
      .toSet

  /** Whether `claims` holds the 66-byte claim `0x2020 || leftpad32(owner) || compute_sig_hash(tx)` under
    * `SECP256K1_VERIFIER`: what the default code asks before it approves or sets a delegate ("Default code"). The
    * 32-byte signature hash, never the 40-byte one.
    */
  def holdsSecp256k1Claim(claims: Set[Claim], owner: Address, sigHash40: ByteString): Boolean =
    claims.contains((Secp256k1Verifier.toUInt256, encodeClaim(addressKey(owner), sigHash40.take(32))))

  /** "Default code", VERIFY mode: whether the default code of `owner` (the frame's resolved target, which has no code)
    * calls `APPROVE` with the frame's scope rather than reverting. It reverts on an empty scope, on any frame data, and
    * without a secp256k1 claim keyed by `owner` over the signature hash. Read by the frame loop and, before any state
    * changes, by the pool's direct evaluation (EIP-8141 "Direct Evaluation of Protocol-Defined Frames").
    */
  def defaultVerifyApproves(f: Frame, owner: Address, sigHash40: ByteString, claims: Set[Claim]): Boolean =
    f.approveScope != Frame.ApproveNone && f.data.isEmpty && holdsSecp256k1Claim(claims, owner, sigHash40)

  /** A proof frame's verifier input (EIP-8141 "Behavior", PROOF mode): `claim || proof`, the claim as [[resolveClaim]]
    * returns it, both length bytes included. A contract verifier's calldata and a protocol verifier's input alike. A
    * frame without a claim (an invalid transaction, never executed) gives its data as it is.
    */
  def proofInput(f: Frame, sigHash40: ByteString): ByteString =
    resolveClaim(f.data, sigHash40).fold(f.data)(claim => claim ++ f.data.drop(claim.length))

  /** One 32-byte digest per proof frame, in frame order: `keccak(data[claim_length(data):])`. */
  def proofDigests(tx: FrameTransaction): Vector[ByteString] =
    tx.frames.filter(_.isProof).map(f => ByteString(kec256(f.data.drop(proofStart(f.data)).toArray)))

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

  /** Decode the payload, `[chain_id, nonce_keys, nonce, sender, frames, fees, blob_versioned_hashes]`. Shapes only;
    * validity is [[staticViolation]]. The six-item payload of earlier devnets (no `nonce_keys`) does not decode.
    */
  def decode(payloadItem: RLPEncodeable): FrameTransaction = payloadItem match
    case RLPList(chainId, keys: RLPList, nonce, sender, frames: RLPList, RLPList(maxFee, maxPrio), blobs: RLPList) =>
      FrameTransaction(
        canon(chainId, "chain id", CanonicalInt.Uint256Bytes),
        keys.items.map(canon(_, "nonce key", CanonicalInt.Uint256Bytes)).toVector,
        canon(nonce, "nonce", CanonicalInt.Uint64Bytes),
        address(sender, "sender"),
        frames.items.map(decodeFrame).toVector,
        canon(maxFee, "max fee", CanonicalInt.Uint256Bytes),
        canon(maxPrio, "max priority fee", CanonicalInt.Uint256Bytes),
        blobs.items.map {
          case RLPValue(b) if b.length == 32 => BlobVersionedHash(ByteString(b))
          case other                         => fail("blob versioned hash", "must be 32 bytes", other)
        }.toList
      )
    case other =>
      fail("payload", "must be [chain_id, nonce_keys, nonce, sender, frames, fees, blob_versioned_hashes]", other)
