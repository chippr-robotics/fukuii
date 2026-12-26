package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Withdrawal

/** Engine API domain types per the execution-apis specification. */

/** Execution payload as delivered by engine_newPayload. */
case class ExecutionPayload(
    parentHash: ByteString,
    feeRecipient: Address,
    stateRoot: ByteString,
    receiptsRoot: ByteString,
    logsBloom: ByteString,
    prevRandao: ByteString,
    blockNumber: BigInt,
    gasLimit: BigInt,
    gasUsed: BigInt,
    timestamp: Long,
    extraData: ByteString,
    baseFeePerGas: BigInt,
    blockHash: ByteString,
    transactions: Seq[ByteString],
    // Shanghai+
    withdrawals: Option[Seq[Withdrawal]] = None,
    // Cancun+
    blobGasUsed: Option[BigInt] = None,
    excessBlobGas: Option[BigInt] = None,
    // Cancun+ (passed as separate newPayload param, not in payload object)
    parentBeaconBlockRoot: Option[ByteString] = None,
    // EIP-4844 (V3+, passed as separate newPayload param at index 1). Each entry is the
    // `SHA256(kzg_commitment)` of a blob; must equal the concatenation of every blob tx's
    // `blobVersionedHashes` in this payload, in order. None when the CL is a pre-Cancun client.
    expectedBlobVersionedHashes: Option[Seq[ByteString]] = None,
    // Prague/Electra+ (EIP-7685, passed as separate newPayload param)
    executionRequests: Option[Seq[ByteString]] = None,
    // Amsterdam+ (ExecutionPayloadV4). The EIP-7928 block access list exactly as the CL sent it: the header commits to
    // keccak256 of THESE bytes, and engine_newPayloadV5 decodes them strictly (BlockAccessList.decode) before the
    // block-hash check. None when the field is absent or null.
    blockAccessList: Option[ByteString] = None,
    // Amsterdam+ (ExecutionPayloadV4, EIP-7843): the beacon slot the payload was built for, a uint64.
    slotNumber: Option[BigInt] = None
)

/** Payload attributes for engine_forkchoiceUpdated (optional payload building). */
case class PayloadAttributes(
    timestamp: Long,
    prevRandao: ByteString,
    suggestedFeeRecipient: Address,
    // Shanghai+
    withdrawals: Option[Seq[Withdrawal]] = None,
    // Cancun+
    parentBeaconBlockRoot: Option[ByteString] = None,
    // Amsterdam+ (PayloadAttributesV4). Decoded for engine_forkchoiceUpdatedV4 only; the V1-V3 methods never read them.
    // `slotNumber` is the new payload's EIP-7843 slot (required); `targetGasLimit` the gas limit the CL wants the chain
    // to converge on (not yet required, B-1213: see EngineApiController.payloadAttributesVersionError).
    slotNumber: Option[BigInt] = None,
    targetGasLimit: Option[BigInt] = None
)

/** Status values for PayloadStatusV1 */
sealed trait PayloadStatus:
  def value: String
object PayloadStatus:
  case object Valid extends PayloadStatus:
    val value = "VALID"
  case object Invalid extends PayloadStatus:
    val value = "INVALID"
  case object Syncing extends PayloadStatus:
    val value = "SYNCING"
  case object Accepted extends PayloadStatus:
    val value = "ACCEPTED"
  case class InvalidBlockHash(msg: String) extends PayloadStatus:
    val value = "INVALID_BLOCK_HASH"

/** Response to engine_newPayload */
case class PayloadStatusV1(
    status: PayloadStatus,
    latestValidHash: Option[ByteString] = None,
    validationError: Option[String] = None
)

/** Response to engine_forkchoiceUpdated */
case class ForkchoiceUpdatedResponse(
    payloadStatus: PayloadStatusV1,
    payloadId: Option[ByteString] = None,
    // The head named is a VALID ancestor of the canonical head and the head was not moved back to it (below the
    // finalized block, paris.md engine_forkchoiceUpdatedV1 point 2; the service has skips of its own too): the fork
    // choice state was not applied, and no payload build begins. For the controller only, which then does not judge
    // the payload attributes (B-1208); it is not part of the JSON answer.
    updateSkipped: Boolean = false
)

/** Payload ID for tracking built payloads */
case class PayloadId(id: ByteString)

/** ExecutionPayloadBodyV2 (execution-apis amsterdam.md), one entry of engine_getPayloadBodiesByHashV2/ByRangeV2: the
  * ExecutionPayloadBodyV1 of a block — its EIP-2718 `transactions`, and `withdrawals` (None, JSON `null`, before
  * Shanghai), JSON-encoded by the same code as V1 so the two versions cannot disagree on them — plus `blockAccessList`:
  * the block's EIP-7928 list, as the canonical RLP its header's `blockAccessListHash` commits to. None (JSON `null`)
  * for a block before Amsterdam, and for an Amsterdam block whose list this node does not hold.
  */
final case class ExecutionPayloadBodyV2(
    transactions: Seq[ByteString],
    withdrawals: Option[Seq[org.json4s.JValue]],
    blockAccessList: Option[ByteString]
)

/** BlobAndProofV2 per EIP-7594 / engine_getBlobsV2 — blob + CELLS_PER_EXT_BLOB cell proofs (48 bytes each). */
case class BlobAndProofV2(blob: ByteString, cellProofs: Seq[ByteString])

/** EIP-4844/EIP-7594 sidecars for the blob transactions of one payload, as returned in the `blobsBundle` envelope of
  * engine_getPayloadV3+ and of `testing_buildBlockV1`.
  *
  * `proofs` are the V1 (per-blob) proofs; `cellProofsPerBlob` are the EIP-7594 PeerDAS cell proofs used by
  * BlobsBundleV2 and engine_getBlobsV2.
  */
case class BlobsBundleData(
    blobs: Seq[ByteString],
    commitments: Seq[ByteString],
    proofs: Seq[ByteString],
    cellProofsPerBlob: Seq[Seq[ByteString]]
)

/** A blobs bundle that cannot cover every versioned hash of its payload (B-754): a blob transaction in the block whose
  * sidecar is missing, undecodable or in another type's network form, or whose proofs or cell proofs could not be
  * computed. A fault of this node, never of the caller: the payload is not served.
  *
  * @param culprit
  *   the transaction whose own sidecar the fault is in (B-903): held for it by no one, undecodable, in another type's
  *   network form, or carrying a blob or commitment c-kzg refuses as an argument (C_KZG_BADARGS). Those bytes do not
  *   change, so the payload build leaves the transaction out and tells the pool. None when c-kzg could not run at all
  *   (no trusted setup, an allocation failure): no transaction explains that.
  * @param undecodable
  *   the sidecar did not decode: when every blob transaction a build tries fails that way, the decoder is blamed, not
  *   them (B-903 review N1)
  */
final class BlobsBundleFault(
    message: String,
    cause: Throwable,
    val culprit: Option[com.chipprbots.ethereum.domain.TxHash] = None,
    val undecodable: Boolean = false
) extends IllegalStateException(message, cause)

/** Result of a proposer-side block build: the sealed block plus the derived artefacts callers need but that are not
  * recoverable from the block alone (receipts drive `blockValue`; executionRequests are EIP-7685's pre-image and the
  * block access list EIP-7928's, only the hashes of which are in the header).
  */
case class BuiltBlock(
    block: com.chipprbots.ethereum.domain.Block,
    receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
    executionRequests: Seq[ByteString],
    // EIP-7928: the access list the block's execution built — what an Amsterdam header's blockAccessListHash commits to
    // and what engine_getPayloadV6 serves. None before Amsterdam.
    blockAccessList: Option[com.chipprbots.ethereum.domain.BlockAccessList] = None,
    // The code the build deployed, by its hash. A build writes no code (B-230): the import of the block writes it, and
    // `testing_commitBlockV1` on the hash store, which keeps the build's writes as the block's state, writes this.
    deployedCode: Map[ByteString, ByteString] = Map.empty,
    // The world the block's execution left, for the node's pending block only (B-624, `EngineApiService
    // .buildPendingBlock`): the `pending` tag's state readers read it as geth reads `Miner.Pending()`'s statedb. None
    // for every Engine API and `testing_*` build, whose payload never carries it, and for a block sealed without
    // execution. Not part of any payload: no hash, root or envelope field depends on it.
    world: Option[com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy] = None
)

/** One engine_getPayload answer, whole: the block and everything its envelope carries that the block cannot give back —
  * the receipts (`blockValue`), the EIP-7685 execution requests (the header holds only their hash) and the EIP-4844
  * blobs bundle. `EngineApiService.resolvePayload` settles it once per payload id and serves it unchanged to every
  * later call, so no part of an answer can differ between two calls for the same payload.
  */
final case class ServedPayload(
    block: com.chipprbots.ethereum.domain.Block,
    receipts: Seq[com.chipprbots.ethereum.domain.Receipt],
    executionRequests: Seq[ByteString],
    blobsBundle: BlobsBundleData,
    // EIP-7928: the RLP block access list of an Amsterdam payload, which engine_getPayloadV6 serves in its
    // ExecutionPayloadV4 and the block itself does not carry (its header holds only the hash). The builder keeps it for
    // every Amsterdam payload it executes; getPayloadV6 refuses a payload that lacks it.
    blockAccessList: Option[ByteString] = None
)
