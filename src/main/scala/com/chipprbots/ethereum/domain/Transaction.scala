package com.chipprbots.ethereum.domain

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex

sealed trait Transaction extends Product with Serializable:
  def nonce: BigInt
  def gasPrice: GasPrice
  def gasLimit: GasAmount
  def receivingAddress: Option[Address]
  def value: BigInt
  def payload: ByteString

  def isContractInit: Boolean = receivingAddress.isEmpty

  protected def receivingAddressString: String =
    receivingAddress.map(_.toString).getOrElse("[Contract creation]")

  protected def payloadString: String =
    s"${if isContractInit then "ContractInit: " else "TransactionData: "}${Hex.toHexString(payload.toArray[Byte])}"

object Transaction:
  val Type01: Byte = 1.toByte
  val Type02: Byte = 2.toByte
  val Type03: Byte = 3.toByte
  val Type04: Byte = 4.toByte

  val MinAllowedType: Byte = 0
  val MaxAllowedType: Byte = 0x7f

  val LegacyThresholdLowerBound: Int = 0xc0
  val LegacyThresholdUpperBound: Int = 0xfe

  def withGasLimit(gl: GasAmount): Transaction => Transaction = {
    case tx: LegacyTransaction         => tx.copy(gasLimit = gl)
    case tx: TransactionWithAccessList => tx.copy(gasLimit = gl)
    case tx: TransactionWithDynamicFee => tx.copy(gasLimit = gl)
    case tx: BlobTransaction           => tx.copy(gasLimit = gl)
    case tx: SetCodeTransaction        => tx.copy(gasLimit = gl)
    // EIP-8141: a frame transaction has no gas field; its limits are per frame and its `gasLimit` is derived.
    case tx: FrameTransaction => tx
  }

  def accessList(tx: Transaction): List[AccessListItem] =
    tx match
      case tx: TransactionWithDynamicFee => tx.accessList
      case tx: TransactionWithAccessList => tx.accessList
      case tx: BlobTransaction           => tx.accessList
      case tx: SetCodeTransaction        => tx.accessList
      case _: LegacyTransaction          => Nil
      case _: FrameTransaction           => Nil // EIP-8141 "No access list"

  /** The EIP-4844 versioned hashes a transaction carries: a blob transaction's, and a frame transaction's (EIP-8141
    * "Blob handling": type 6 contributes to the block's `blob_gas_used` and counts against the blob limits like type
    * 3). Empty for every other type. Every count of a block's blobs reads this, so no type is left out.
    */
  def blobVersionedHashes(tx: Transaction): Seq[BlobVersionedHash] = tx match
    case bt: BlobTransaction  => bt.blobVersionedHashes
    case ft: FrameTransaction => ft.blobVersionedHashes
    case _                    => Nil

  /** Compute the effective gas price for a transaction given the block's baseFee. For Type-2 (EIP-1559):
    * min(maxFeePerGas, baseFee + maxPriorityFeePerGas) For Legacy and Type-1: gasPrice (baseFee is ignored)
    *
    * A frame transaction (EIP-8141) reads its GASPRICE, which also depends on the including block's blob base fee when
    * it carries blobs; this form passes 0, exact only for a frame transaction without blobs. Use the three-argument
    * form wherever the block is known.
    */
  def effectiveGasPrice(tx: Transaction, baseFee: Option[BigInt]): BigInt = effectiveGasPrice(tx, baseFee, BigInt(0))

  /** [[effectiveGasPrice]] with the including block's EIP-4844 blob base fee, which only a frame transaction's GASPRICE
    * reads (EIP-8141 "Fee budget": `base_fee_per_gas + max_priority_fee // max_gas`, where `max_priority_fee` is capped
    * by `max_fee - required_max_fee` and `required_max_fee` includes the blob fee).
    */
  def effectiveGasPrice(tx: Transaction, baseFee: Option[BigInt], blobBaseFee: BigInt): BigInt =
    tx match
      case tx: TransactionWithDynamicFee =>
        val base = baseFee.getOrElse(BigInt(0))
        tx.maxFeePerGas.min(base + tx.maxPriorityFeePerGas)
      case tx: BlobTransaction =>
        val base = baseFee.getOrElse(BigInt(0))
        tx.maxFeePerGas.min(base + tx.maxPriorityFeePerGas)
      case tx: SetCodeTransaction =>
        val base = baseFee.getOrElse(BigInt(0))
        tx.maxFeePerGas.min(base + tx.maxPriorityFeePerGas)
      // EIP-8141 "Fee budget": the GASPRICE value
      case tx: FrameTransaction => FrameTransaction.gasPriceAt(tx, baseFee.getOrElse(BigInt(0)), blobBaseFee)
      case _                    => tx.gasPrice.value

  extension (transactionType: Byte)
    def isValidTransactionType: Boolean = transactionType >= MinAllowedType && transactionType <= MaxAllowedType

  extension (binaryData: Array[Byte])
    def isValidTransactionType: Boolean = binaryData.length == 1 && binaryData.head.isValidTransactionType

sealed trait TypedTransaction extends Transaction

object LegacyTransaction:
  val NonceLength = 32
  val GasLength = 32
  val ValueLength = 32

  def apply(
      nonce: BigInt,
      gasPrice: GasPrice,
      gasLimit: GasAmount,
      receivingAddress: Address,
      value: BigInt,
      payload: ByteString
  ): LegacyTransaction =
    LegacyTransaction(nonce, gasPrice, gasLimit, Some(receivingAddress), value, payload)

case class LegacyTransaction(
    nonce: BigInt,
    gasPrice: GasPrice,
    gasLimit: GasAmount,
    receivingAddress: Option[Address],
    value: BigInt,
    payload: ByteString
) extends Transaction:

  override def toString: String =
    s"LegacyTransaction {" +
      s"nonce: $nonce " +
      s"gasPrice: $gasPrice " +
      s"gasLimit: $gasLimit " +
      s"receivingAddress: $receivingAddressString " +
      s"value: $value wei " +
      s"payload: $payloadString " +
      s"}"

object TransactionWithAccessList:
  def apply(
      chainId: BigInt,
      nonce: BigInt,
      gasPrice: GasPrice,
      gasLimit: GasAmount,
      receivingAddress: Address,
      value: BigInt,
      payload: ByteString,
      accessList: List[AccessListItem]
  ): TransactionWithAccessList =
    TransactionWithAccessList(chainId, nonce, gasPrice, gasLimit, Some(receivingAddress), value, payload, accessList)

case class TransactionWithAccessList(
    chainId: BigInt,
    nonce: BigInt,
    gasPrice: GasPrice,
    gasLimit: GasAmount,
    receivingAddress: Option[Address],
    value: BigInt,
    payload: ByteString,
    accessList: List[AccessListItem]
) extends TypedTransaction:
  override def toString: String =
    s"TransactionWithAccessList {" +
      s"nonce: $nonce " +
      s"gasPrice: $gasPrice " +
      s"gasLimit: $gasLimit " +
      s"receivingAddress: $receivingAddressString " +
      s"value: $value wei " +
      s"payload: $payloadString " +
      s"accessList: $accessList" +
      s"}"

object TransactionWithDynamicFee:
  def apply(
      chainId: BigInt,
      nonce: BigInt,
      maxPriorityFeePerGas: BigInt,
      maxFeePerGas: BigInt,
      gasLimit: GasAmount,
      receivingAddress: Address,
      value: BigInt,
      payload: ByteString,
      accessList: List[AccessListItem]
  ): TransactionWithDynamicFee =
    TransactionWithDynamicFee(
      chainId,
      nonce,
      maxPriorityFeePerGas,
      maxFeePerGas,
      gasLimit,
      Some(receivingAddress),
      value,
      payload,
      accessList
    )

/** EIP-1559 Type-2 transaction with dynamic fee market. gasPrice is defined as maxFeePerGas for upfront cost
  * calculation compatibility.
  */
case class TransactionWithDynamicFee(
    chainId: BigInt,
    nonce: BigInt,
    maxPriorityFeePerGas: BigInt,
    maxFeePerGas: BigInt,
    gasLimit: GasAmount,
    receivingAddress: Option[Address],
    value: BigInt,
    payload: ByteString,
    accessList: List[AccessListItem]
) extends TypedTransaction:

  /** For upfront cost calculation, use maxFeePerGas as the worst-case gas price */
  override def gasPrice: GasPrice = GasPrice(maxFeePerGas)

  override def toString: String =
    s"TransactionWithDynamicFee {" +
      s"nonce: $nonce " +
      s"maxPriorityFeePerGas: $maxPriorityFeePerGas " +
      s"maxFeePerGas: $maxFeePerGas " +
      s"gasLimit: $gasLimit " +
      s"receivingAddress: $receivingAddressString " +
      s"value: $value wei " +
      s"payload: $payloadString " +
      s"accessList: $accessList" +
      s"}"

case class AccessListItem(address: Address, storageKeys: List[StorageKey]) // bytes32

/** EIP-4844 Type-3 blob transaction. Introduces maxFeePerBlobGas and blobVersionedHashes for blob-carrying
  * transactions. Must have a To address (no contract creation). gasPrice is defined as maxFeePerGas for upfront cost
  * calculation compatibility.
  */
case class BlobTransaction(
    chainId: BigInt,
    nonce: BigInt,
    maxPriorityFeePerGas: BigInt,
    maxFeePerGas: BigInt,
    gasLimit: GasAmount,
    receivingAddress: Option[Address],
    value: BigInt,
    payload: ByteString,
    accessList: List[AccessListItem],
    maxFeePerBlobGas: BigInt,
    blobVersionedHashes: List[BlobVersionedHash]
) extends TypedTransaction:
  override def gasPrice: GasPrice = GasPrice(maxFeePerGas)

  override def toString: String =
    s"BlobTransaction {" +
      s"nonce: $nonce " +
      s"maxPriorityFeePerGas: $maxPriorityFeePerGas " +
      s"maxFeePerGas: $maxFeePerGas " +
      s"gasLimit: $gasLimit " +
      s"receivingAddress: $receivingAddressString " +
      s"value: $value wei " +
      s"payload: $payloadString " +
      s"accessList: $accessList " +
      s"maxFeePerBlobGas: $maxFeePerBlobGas " +
      s"blobVersionedHashes: ${blobVersionedHashes.size} hashes" +
      s"}"

object BlobTransaction:
  def apply(
      chainId: BigInt,
      nonce: BigInt,
      maxPriorityFeePerGas: BigInt,
      maxFeePerGas: BigInt,
      gasLimit: GasAmount,
      receivingAddress: Address,
      value: BigInt,
      payload: ByteString,
      accessList: List[AccessListItem],
      maxFeePerBlobGas: BigInt,
      blobVersionedHashes: List[BlobVersionedHash]
  ): BlobTransaction =
    BlobTransaction(
      chainId,
      nonce,
      maxPriorityFeePerGas,
      maxFeePerGas,
      gasLimit,
      Some(receivingAddress),
      value,
      payload,
      accessList,
      maxFeePerBlobGas,
      blobVersionedHashes
    )

/** EIP-7702 authorization tuple signed by the authority (account being delegated). */
case class SetCodeAuthorization(
    chainId: BigInt,
    address: Address,
    nonce: BigInt,
    v: BigInt,
    r: BigInt,
    s: BigInt
)

/** EIP-7702 Type-4 transaction: Set EOA Account Code. Similar to EIP-1559 but with an additional authorization list.
  * Must have a To address (no contract creation). gasPrice is defined as maxFeePerGas for upfront cost calculation
  * compatibility.
  */
case class SetCodeTransaction(
    chainId: BigInt,
    nonce: BigInt,
    maxPriorityFeePerGas: BigInt,
    maxFeePerGas: BigInt,
    gasLimit: GasAmount,
    receivingAddress: Option[Address],
    value: BigInt,
    payload: ByteString,
    accessList: List[AccessListItem],
    authorizationList: List[SetCodeAuthorization]
) extends TypedTransaction:
  override def gasPrice: GasPrice = GasPrice(maxFeePerGas)

  override def toString: String =
    s"SetCodeTransaction {" +
      s"nonce: $nonce " +
      s"maxPriorityFeePerGas: $maxPriorityFeePerGas " +
      s"maxFeePerGas: $maxFeePerGas " +
      s"gasLimit: $gasLimit " +
      s"receivingAddress: $receivingAddressString " +
      s"value: $value wei " +
      s"payload: $payloadString " +
      s"accessList: $accessList " +
      s"authorizationList: ${authorizationList.size} auths" +
      s"}"

object SetCodeTransaction:

  /** EIP-7702 delegation prefix: 0xef0100 */
  val DelegationPrefix: Array[Byte] = Array(0xef.toByte, 0x01.toByte, 0x00.toByte)
  val DelegationCodeLength: Int = 23 // 3 prefix + 20 address

  def isDelegation(code: ByteString): Boolean =
    code.length == DelegationCodeLength && code.startsWith(ByteString(DelegationPrefix))

  def parseDelegation(code: ByteString): Option[Address] =
    if isDelegation(code) then Some(Address(code.drop(3)))
    else None

  def addressToDelegation(addr: Address): ByteString =
    ByteString(DelegationPrefix) ++ addr.bytes

  /** EIP-7851 (ETH Bogotá): the ECDSA-disabled delegation prefix, `0xef0101`. An account whose code is `0xef0101 ||
    * address` executes like an EIP-7702 delegation, but its key can neither send a transaction nor sign an
    * authorization.
    */
  val EcdsaDisabledDelegationPrefix: Array[Byte] = Array(0xef.toByte, 0x01.toByte, 0x01.toByte)

  /** Whether `code` is exactly `0xef0101 || address` (execution-specs `is_ecdsa_disabled_delegation`). */
  def isEcdsaDisabledDelegation(code: ByteString): Boolean =
    code.length == DelegationCodeLength && code(0) == 0xef.toByte && code(1) == 0x01.toByte && code(2) == 0x01.toByte

  /** EIP-7851: whether `code` is a 23-byte delegation indicator of either prefix, `0xef0100` or `0xef0101`
    * (execution-specs `forks/bogota` `is_valid_delegation`). Callers that are not fork-aware keep [[isDelegation]];
    * consensus code asks [[com.chipprbots.ethereum.vm.EvmConfig.delegationTarget]], which picks by fork.
    */
  def isAnyDelegation(code: ByteString): Boolean =
    code.length == DelegationCodeLength && code(0) == 0xef.toByte && code(1) == 0x01.toByte &&
      (code(2) == 0x00.toByte || code(2) == 0x01.toByte)

  /** The delegate of a delegation indicator of either prefix (EIP-7851); see [[isAnyDelegation]]. */
  def parseAnyDelegation(code: ByteString): Option[Address] =
    if isAnyDelegation(code) then Some(Address(code.drop(3)))
    else None

  /** `0xef0101 || addr`: the ECDSA-disabled delegation EIP-7851's SETSELFDELEGATE and EIP-8141's set-delegate write. */
  def addressToEcdsaDisabledDelegation(addr: Address): ByteString =
    ByteString(EcdsaDisabledDelegationPrefix) ++ addr.bytes

/** An EIP-8141 frame transaction, type 0x06: `[chain_id, nonce_keys, nonce, sender, frames, [max_fee,
  * max_priority_fee_per_gas], blob_versioned_hashes]` (EIP-8141 @ 2a8d5a46). `nonce_keys` is reserved for EIP-8250 and
  * must be empty: a transaction that carries a key decodes, re-encodes and hashes byte-exactly, and is invalid.
  *
  * It has no outer signature ([[TxSignature.FrameProofs]]), no recipient, no value and no calldata of its own; the
  * generic [[Transaction]] members answer for it as follows, and every execution path must take the frame branch rather
  * than read them:
  *   - `gasLimit`: `max_gas`, which depends on the transaction alone;
  *   - `gasPrice`: `max_fee / max_gas`, the per-gas budget the pool can order by;
  *   - `receivingAddress`: `None`, and `isContractInit` is false;
  *   - `value` 0 and `payload` empty.
  */
final case class FrameTransaction(
    chainId: BigInt,
    nonceKeys: Vector[BigInt],
    nonce: BigInt,
    sender: Address,
    frames: Vector[Frame],
    maxFee: BigInt,
    maxPriorityFeePerGas: BigInt,
    blobVersionedHashes: List[BlobVersionedHash]
) extends TypedTransaction:
  override def gasLimit: GasAmount = GasAmount(FrameTransaction.maxGas(this))
  override def gasPrice: GasPrice =
    val g = gasLimit.value
    GasPrice(if g == 0 then BigInt(0) else maxFee / g)
  override def receivingAddress: Option[Address] = None
  override def isContractInit: Boolean = false
  override def value: BigInt = 0
  override def payload: ByteString = ByteString.empty

  override def toString: String =
    s"FrameTransaction { chainId: $chainId nonceKeys: ${nonceKeys.size} nonce: $nonce sender: $sender frames: ${frames.size} " +
      s"maxFee: $maxFee maxPriorityFeePerGas: $maxPriorityFeePerGas blobs: ${blobVersionedHashes.size} }"

object FrameTransaction extends FrameTransactionRules
