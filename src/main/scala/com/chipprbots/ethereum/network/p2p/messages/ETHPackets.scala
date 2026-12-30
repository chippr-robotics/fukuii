package com.chipprbots.ethereum.network.p2p.messages

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockBody.toBlockBody
import com.chipprbots.ethereum.domain.BlockHeaderImplicits.*
import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.forkid.ForkId.*
import com.chipprbots.ethereum.network.p2p.Message
import com.chipprbots.ethereum.network.p2p.MessageSerializableImplicit
import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.rlp.RLPCodec.xmap
import com.chipprbots.ethereum.rlp.RLPImplicitConversions.*
import com.chipprbots.ethereum.rlp.RLPImplicits.given
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex
import com.chipprbots.ethereum.utils.ByteUtils

/** ETH/68+ wire protocol packet definitions — the single canonical source.
  *
  * Analogous to: go-ethereum eth/protocols/eth/protocol.go Erigon p2p/protocols/eth/protocol.go Reth
  * crates/net/eth-wire-types/src/message.rs
  *
  * NAMING RULE (universal consensus across all 5 reference clients): No version suffix: wire format IDENTICAL across
  * ETH68-ETH71. Version suffix: wire format DIFFERS between supported versions.
  *
  * MESSAGE CODE TABLE (Fukuii wire codes = std + 0x10, capability framing offset): Wire Std Message Object Versions
  * 0x10 (0x00) Status (ETH68) Status68 ETH68 only (TD) 0x10 (0x00) Status (ETH69) Status69 ETH69+ (no TD) 0x11 (0x01)
  * NewBlockHashes NewBlockHashes ETH68-71 (unchanged) 0x12 (0x02) Transactions SignedTransactions ETH68-71 (unchanged)
  * 0x13 (0x03) GetBlockHeaders GetBlockHeaders ETH68-71 (unchanged) 0x14 (0x04) BlockHeaders BlockHeaders ETH68-71
  * (unchanged) 0x15 (0x05) GetBlockBodies GetBlockBodies ETH68-71 (unchanged) 0x16 (0x06) BlockBodies BlockBodies
  * ETH68-71 (unchanged) 0x17 (0x07) NewBlock NewBlock ETH68-71 (unchanged) 0x18 (0x08) NewPooledTxHashes
  * NewPooledTransactionHashes ETH68-71 (unchanged) 0x19 (0x09) GetPooledTransactions GetPooledTransactions ETH68-71
  * (unchanged) 0x1a (0x0a) PooledTransactions PooledTransactions ETH68-71 (unchanged) 0x1d (0x0d) GetNodeData REJECTED
  * (EIP-4938) ETH68+ 0x1e (0x0e) NodeData REJECTED (EIP-4938) ETH68+ 0x1f (0x0f) GetReceipts GetReceipts ETH68-69 (GET
  * unchanged) 0x20 (0x10) Receipts (ETH68) Receipts68 ETH68 (bloom present) 0x20 (0x10) Receipts (ETH69) Receipts69
  * ETH69 (bloom absent, EIP-7642) 0x21 (0x11) BlockRangeUpdate BlockRangeUpdate ETH69+ (new)
  *
  * No imports from ETH62-67 or BaseETH6XMessages. All definitions are standalone. This replaces the scattered
  * definitions across ETH62.scala through ETH67.scala and BaseETH6XMessages.scala once those files are retired.
  */
object ETHPackets:

  // Replaces ETH66.HasRequestId once ETH66 is deleted.
  trait HasRequestId:
    def requestId: BigInt

  // Replaces ETHPackets.nextRequestId once ETH66 is deleted.
  private val requestIdCounter = new java.util.concurrent.atomic.AtomicLong(1L)
  def nextRequestId: BigInt = BigInt(requestIdCounter.getAndIncrement())

  // ── RLP CODECS (copied from BaseETH6XMessages — needed for AccessListItem, SetCodeAuthorization) ──

  implicit val addressCodec: RLPCodec[Address] =
    implicitly[RLPCodec[Array[Byte]]].xmap(Address(_), _.toArray)

  implicit val accessListItemCodec: RLPCodec[AccessListItem] =
    RLPCodec.instance[AccessListItem](
      { case AccessListItem(address, storageKeys) =>
        RLPList(address, toRlpList(storageKeys.map(sk => UInt256(sk.value).bytes.toArray)))
      },
      {
        // A tuple is exactly [address, [storageKeys...]] (go-ethereum types.AccessTuple). Any other shape, the empty
        // list included, fails the decode.
        case RLPList(rlpAddress, rlpStorageKeys: RLPList) =>
          AccessListItem(
            decodeAccessListAddress(rlpAddress),
            rlpStorageKeys.items.toList.map(decodeAccessListStorageKey)
          )
        case other =>
          RLPException.decodeError("access list tuple", "expected a list of an address and a list of keys", List(other))
      }
    )

  /** An access-list storage key is a byte string of exactly 32 bytes, as go-ethereum decodes it into `common.Hash` (rlp
    * decodeByteArray: "input string too short/long") and Besu reads it with `readBytes32`. Any other length, or a list,
    * fails the decode of the whole transaction.
    */
  private[messages] def decodeAccessListStorageKey(item: RLPEncodeable): StorageKey =
    item match
      case RLPValue(bytes) if bytes.length == StorageKeyLength => StorageKey(BigInt(1, bytes))
      case RLPValue(bytes) =>
        RLPException.decodeError(
          "access list storage key",
          s"must be $StorageKeyLength bytes, got ${bytes.length}",
          List(item)
        )
      case other => RLPException.decodeError("access list storage key", "expected a byte string", List(other))

  final private val StorageKeyLength = 32

  /** An access-list address is a byte string of exactly 20 bytes, as go-ethereum decodes it into `common.Address` and
    * Besu reads it with `readBytes(20)`. Any other length, or a list, fails the decode of the whole transaction.
    */
  private[messages] def decodeAccessListAddress(item: RLPEncodeable): Address =
    item match
      case RLPValue(bytes) if bytes.length == Address.Length => Address(bytes)
      case RLPValue(bytes) =>
        RLPException.decodeError(
          "access list address",
          s"must be ${Address.Length} bytes, got ${bytes.length}",
          List(item)
        )
      case other => RLPException.decodeError("access list address", "expected a byte string", List(other))

  /** A transaction's `to` field, matched to go-ethereum's types:
    *   - types 0, 1 and 2: `*common.Address` with `rlp:"nil"` (tx_legacy.go, tx_access_list.go, tx_dynamic_fee.go), so
    *     the empty string is a contract creation and anything else is exactly 20 bytes;
    *   - types 3 and 4: `common.Address` (tx_blob.go, tx_setcode.go), so exactly 20 bytes, and the empty string is
    *     rejected: neither type can create a contract.
    */
  private[messages] def decodeTo(item: RLPValue, creationAllowed: Boolean): Option[Address] =
    val bytes = item.bytes
    if bytes.isEmpty && creationAllowed then None
    else if bytes.length == Address.Length then Some(Address(bytes))
    else
      RLPException.decodeError(
        "transaction to",
        s"must be ${Address.Length} bytes${if creationAllowed then " or empty" else ""}, got ${bytes.length}",
        List(item)
      )

  implicit val setCodeAuthorizationCodec: RLPCodec[SetCodeAuthorization] =
    RLPCodec.instance[SetCodeAuthorization](
      { case SetCodeAuthorization(chainId, address, nonce, v, r, s) =>
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(chainId)),
          address,
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(nonce)),
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(v)),
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(r)),
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(s))
        )
      },
      {
        // A tuple is exactly [chainId, address, nonce, yParity, r, s] (go-ethereum types.SetCodeAuthorization). Any
        // other shape fails the decode of the whole transaction.
        case RLPList(rlpChainId, rlpAddress, rlpNonce, rlpV, rlpR, rlpS) =>
          SetCodeAuthorization(
            decodeAuthorizationInt(rlpChainId, "chainId", maxBytes = 32),
            decodeAuthorizationAddress(rlpAddress),
            decodeAuthorizationInt(rlpNonce, "nonce", maxBytes = 8),
            decodeAuthorizationInt(rlpV, "yParity", maxBytes = 1),
            decodeAuthorizationInt(rlpR, "r", maxBytes = 32),
            decodeAuthorizationInt(rlpS, "s", maxBytes = 32)
          )
        case other =>
          RLPException.decodeError("authorization tuple", "expected a list of exactly 6 items", List(other))
      }
    )

  /** An authorization's address is a byte string of exactly 20 bytes, as go-ethereum decodes it into `common.Address`
    * (rlp decodeByteArray: "input string too short/long"). Any other length, or a list, fails the decode of the whole
    * transaction. The shared `addressCodec` pads or truncates, so it is not used here.
    */
  private[messages] def decodeAuthorizationAddress(item: RLPEncodeable): Address =
    item match
      case RLPValue(bytes) if bytes.length == Address.Length => Address(bytes)
      case RLPValue(bytes) =>
        RLPException.decodeError(
          "authorization address",
          s"must be ${Address.Length} bytes, got ${bytes.length}",
          List(item)
        )
      case other => RLPException.decodeError("authorization address", "expected a byte string", List(other))

  /** An authorization's integer field, decoded as go-ethereum decodes `uint256.Int` (chainId, r, s: at most 32 bytes,
    * rlp ReadUint256), `uint64` (nonce: at most 8 bytes) and `uint8` (yParity: at most 1 byte) with rlp Stream.uint: a
    * longer string overflows, and a leading zero byte is not canonical (ErrCanonInt), which covers the single byte 0x00
    * as well; zero is the empty string. A list fails too. A one-byte value below 0x80 written as a one-byte string (`81
    * 05`, rlp ErrCanonSize) reads the same as `05` once parsed, so it cannot be told apart here.
    */
  private[messages] def decodeAuthorizationInt(item: RLPEncodeable, field: String, maxBytes: Int): BigInt =
    item match
      case RLPValue(bytes) if bytes.length > maxBytes =>
        RLPException.decodeError(
          s"authorization $field",
          s"must be at most $maxBytes bytes, got ${bytes.length}",
          List(item)
        )
      case RLPValue(bytes) if bytes.nonEmpty && bytes(0) == 0 =>
        RLPException.decodeError(s"authorization $field", "non-canonical integer: leading zero byte", List(item))
      case RLPValue(bytes) => BigInt(1, bytes)
      case other           => RLPException.decodeError(s"authorization $field", "expected a byte string", List(other))

  // ── TYPED TRANSACTION HELPERS ────────────────────────────────────────────────
  // Copied from ETHPackets.TypedTransaction — needed by SignedTransactions and PooledTransactions.

  object TypedTransaction:
    extension (encodables: Seq[RLPEncodeable])
      def toTypedRLPEncodables: Seq[RLPEncodeable] =
        import Transaction.isValidTransactionType
        val result = new scala.collection.mutable.ArrayBuffer[RLPEncodeable](encodables.size)
        var i = 0
        val items = encodables.toIndexedSeq
        val len = items.size
        while i < len do
          items(i) match
            case RLPValue(v) if v.isValidTransactionType && i + 1 < len =>
              items(i + 1) match
                case rlpList: RLPList =>
                  result += PrefixedRLPEncodable(v.head, rlpList)
                  i += 2
                case _ =>
                  result += items(i)
                  i += 1
            case RLPValue(v) if v.length > 1 && v.head.isValidTransactionType =>
              // go-ethereum decodes the payload with rlp.DecodeBytes: nothing may follow it
              try
                rawDecodeExact(v.tail) match
                  case rlpList: RLPList => result += PrefixedRLPEncodable(v.head, rlpList)
                  case _                => result += RLPValue(v)
              catch case _: Throwable => result += RLPValue(v)
              i += 1
            case other =>
              result += other
              i += 1
        result.toSeq

  // ── STATUS — version-suffixed: ETH68 has TD, ETH69 does not ──────────────────
  //
  // Reference: Reth status.rs: Status / StatusEth69
  //            Erigon protocol.go: StatusPacket / StatusPacket69
  //            Nethermind V68/Messages/StatusMessage.cs / V69/Messages/StatusMessage69.cs
  //
  // Source: ETH64.scala (Status68), ETH69.scala (Status69)

  object Status68:
    case class Status68(
        protocolVersion: Int,
        networkId: Long,
        totalDifficulty: BigInt,
        bestHash: ByteString,
        genesisHash: ByteString,
        forkId: ForkId
    ) extends Message:
      override def toString: String =
        s"Status68 { v=$protocolVersion, net=$networkId, td=$totalDifficulty, " +
          s"best=${Hex.toHexString(bestHash.toArray[Byte])}, genesis=${Hex.toHexString(genesisHash.toArray[Byte])}, " +
          s"forkId=$forkId }"
      override def toShortString: String = toString
      override def code: Int = Codes.StatusCode

    object Status68:
      implicit class Status68Enc(val underlyingMsg: Status68)
          extends MessageSerializableImplicit[Status68](underlyingMsg)
          with RLPSerializable:
        override def code: Int = Codes.StatusCode
        override def toRLPEncodable: RLPEncodeable =
          import msg.*
          RLPList(
            RLPValue(ByteUtils.bigIntToUnsignedByteArray(BigInt(protocolVersion))),
            RLPValue(ByteUtils.bigIntToUnsignedByteArray(BigInt(networkId))),
            RLPValue(ByteUtils.bigIntToUnsignedByteArray(totalDifficulty)),
            RLPValue(bestHash.toArray[Byte]),
            RLPValue(genesisHash.toArray[Byte]),
            forkId.toRLPEncodable
          )

      extension (bytes: Array[Byte])
        def toStatus68: Status68 = rawDecode(bytes) match
          case RLPList(
                RLPValue(protocolVersionBytes),
                RLPValue(networkIdBytes),
                RLPValue(totalDifficultyBytes),
                RLPValue(bestHashBytes),
                RLPValue(genesisHashBytes),
                forkId
              ) =>
            Status68(
              ByteUtils.bytesToBigInt(protocolVersionBytes).toInt,
              ByteUtils.bytesToBigInt(networkIdBytes).toLong,
              ByteUtils.bytesToBigInt(totalDifficultyBytes),
              ByteString(bestHashBytes),
              ByteString(genesisHashBytes),
              decode[ForkId](forkId)
            )
          case _ => throw new RuntimeException("Cannot decode Status68")

  object Status69:
    case class Status69(
        protocolVersion: Int,
        networkId: Long,
        genesisHash: ByteString,
        forkId: ForkId,
        earliestBlock: BigInt,
        latestBlock: BigInt,
        latestBlockHash: ByteString
    ) extends Message:
      override val code: Int = Codes.StatusCode
      override def toShortString: String = toString
      override def toString: String =
        s"Status69(v=$protocolVersion, net=$networkId, genesis=${genesisHash.take(4).toHex}..., " +
          s"forkId=$forkId, earliest=$earliestBlock, latest=$latestBlock, " +
          s"latestHash=${latestBlockHash.take(4).toHex}...)"

    object Status69:
      implicit class Status69Enc(val underlyingMsg: Status69)
          extends MessageSerializableImplicit[Status69](underlyingMsg)
          with RLPSerializable:
        override def code: Int = Codes.StatusCode
        override def toRLPEncodable: RLPEncodeable =
          import msg.*
          RLPList(
            RLPValue(ByteUtils.bigIntToUnsignedByteArray(protocolVersion)),
            RLPValue(ByteUtils.bigIntToUnsignedByteArray(networkId)),
            RLPValue(genesisHash.toArray[Byte]),
            forkId.toRLPEncodable,
            RLPValue(ByteUtils.bigIntToUnsignedByteArray(earliestBlock)),
            RLPValue(ByteUtils.bigIntToUnsignedByteArray(latestBlock)),
            RLPValue(latestBlockHash.toArray[Byte])
          )

      extension (bytes: Array[Byte])
        // Two-arm decode: canonical match + catch-all stub.
        // The catch-all covers all off-spec STATUS shapes (ETH/68-shaped, legacy 6-field,
        // ≥8-field extensions, no-forkId variants) without requiring a new arm per variant.
        // Stub uses empty genesisHash so the upstream networkId/genesis check always rejects
        // via UselessPeer rather than crashing the codec with DECODE_ERROR.
        def toStatus69: Status69 = rawDecode(bytes) match
          // (1) Canonical 7-field EIP-7642 — geth/besu/reth/nethermind on a real eth/69 chain.
          case RLPList(
                RLPValue(protocolVersionBytes),
                RLPValue(networkIdBytes),
                RLPValue(genesisHashBytes),
                forkIdRlp: RLPList,
                RLPValue(earliestBlockBytes),
                RLPValue(latestBlockBytes),
                RLPValue(latestBlockHashBytes)
              ) =>
            Status69(
              ByteUtils.bytesToBigInt(protocolVersionBytes).toInt,
              ByteUtils.bytesToBigInt(networkIdBytes).toLong,
              ByteString(genesisHashBytes),
              decode[ForkId](forkIdRlp),
              ByteUtils.bytesToBigInt(earliestBlockBytes),
              ByteUtils.bytesToBigInt(latestBlockBytes),
              ByteString(latestBlockHashBytes)
            )
          // (2) Anything else: extract version+networkId for tracing, stub the rest.
          // Observed variants: ETH/68-shape (TD+bestHash), legacy 6-field (no earliestBlock),
          // ≥8-field extensions, all-RLPValue (no forkId list). All are off-network or
          // off-spec and will be rejected by the genesis/networkId check as UselessPeer.
          case RLPList(RLPValue(protocolVersionBytes), RLPValue(networkIdBytes), _*) =>
            Status69(
              ByteUtils.bytesToBigInt(protocolVersionBytes).toInt,
              ByteUtils.bytesToBigInt(networkIdBytes).toLong,
              genesisHash = ByteString.empty,
              forkId = ForkId(0, None),
              earliestBlock = BigInt(0),
              latestBlock = BigInt(0),
              latestBlockHash = ByteString.empty
            )
          case other =>
            val fieldCount = other match
              case RLPList(items*) => items.length; case _ => -1
            throw new RuntimeException(s"Cannot decode Status69 (got $fieldCount fields): $other")

  // ── Status70 — ETH70 Status message (also serves ETH71 and ETH72) ────────────
  //
  // ETH70 does not change the Status wire format vs ETH69 (still 7 fields, no TD).
  // A separate type keeps ETH70's decoder self-contained: if ETH69 is deprecated and
  // Status69 is removed, ETH70 continues to compile without modification.
  //
  // ETH71 (EIP-8159) and ETH72 (EIP-8070) do not touch Status either — go-ethereum defines
  // exactly ONE `StatusPacket` struct for the whole 69-72 range (eth/protocols/eth/protocol.go;
  // `Handshake()` in handshake.go sends it unconditionally on every version). ETH71MessageDecoder
  // and ETH72MessageDecoder therefore reuse this same Status70 type rather than adding
  // Status71/Status72 duplicates — matching the reference means matching ITS one-type choice, not
  // multiplying wrapper types for versions that carry no wire difference.
  //
  // Wire: [protocolVersion, networkId, genesisHash, forkId, earliestBlock, latestBlock, latestBlockHash]
  // Reference: EIP-7706 — Status format unchanged from EIP-7642.

  object Status70:
    case class Status70(
        protocolVersion: Int,
        networkId: Long,
        genesisHash: ByteString,
        forkId: ForkId,
        earliestBlock: BigInt,
        latestBlock: BigInt,
        latestBlockHash: ByteString
    ) extends Message:
      override val code: Int = Codes.StatusCode
      override def toShortString: String = toString
      override def toString: String =
        s"Status70(v=$protocolVersion, net=$networkId, genesis=${genesisHash.take(4).toHex}..., " +
          s"forkId=$forkId, earliest=$earliestBlock, latest=$latestBlock, " +
          s"latestHash=${latestBlockHash.take(4).toHex}...)"

    object Status70:
      implicit class Status70Enc(val underlyingMsg: Status70)
          extends MessageSerializableImplicit[Status70](underlyingMsg)
          with RLPSerializable:
        override def code: Int = Codes.StatusCode
        override def toRLPEncodable: RLPEncodeable =
          import msg.*
          RLPList(
            RLPValue(ByteUtils.bigIntToUnsignedByteArray(protocolVersion)),
            RLPValue(ByteUtils.bigIntToUnsignedByteArray(networkId)),
            RLPValue(genesisHash.toArray[Byte]),
            forkId.toRLPEncodable,
            RLPValue(ByteUtils.bigIntToUnsignedByteArray(earliestBlock)),
            RLPValue(ByteUtils.bigIntToUnsignedByteArray(latestBlock)),
            RLPValue(latestBlockHash.toArray[Byte])
          )

      extension (bytes: Array[Byte])
        // Two-arm decode: canonical match + catch-all stub. Mirrors Status69Dec.
        def toStatus70: Status70 = rawDecode(bytes) match
          // (1) Canonical 7-field EIP-7706 shape.
          case RLPList(
                RLPValue(protocolVersionBytes),
                RLPValue(networkIdBytes),
                RLPValue(genesisHashBytes),
                forkIdRlp: RLPList,
                RLPValue(earliestBlockBytes),
                RLPValue(latestBlockBytes),
                RLPValue(latestBlockHashBytes)
              ) =>
            Status70(
              ByteUtils.bytesToBigInt(protocolVersionBytes).toInt,
              ByteUtils.bytesToBigInt(networkIdBytes).toLong,
              ByteString(genesisHashBytes),
              decode[ForkId](forkIdRlp),
              ByteUtils.bytesToBigInt(earliestBlockBytes),
              ByteUtils.bytesToBigInt(latestBlockBytes),
              ByteString(latestBlockHashBytes)
            )
          // (2) Anything else: stub for clean UselessPeer rejection. See Status69Dec for observed variants.
          case RLPList(RLPValue(protocolVersionBytes), RLPValue(networkIdBytes), _*) =>
            Status70(
              ByteUtils.bytesToBigInt(protocolVersionBytes).toInt,
              ByteUtils.bytesToBigInt(networkIdBytes).toLong,
              genesisHash = ByteString.empty,
              forkId = ForkId(0, None),
              earliestBlock = BigInt(0),
              latestBlock = BigInt(0),
              latestBlockHash = ByteString.empty
            )
          case other =>
            val fieldCount = other match
              case RLPList(items*) => items.length; case _ => -1
            throw new RuntimeException(s"Cannot decode Status70 (got $fieldCount fields): $other")

  // ── NO-SUFFIX MESSAGES (wire format unchanged ETH68-71) ──────────────────────

  object NewBlockHashes:
    case class BlockHash(hash: ByteString, number: BigInt):
      override def toString: String =
        s"BlockHash { hash: ${Hex.toHexString(hash.toArray[Byte])} number: $number }"

    object BlockHash:
      extension (blockHash: BlockHash)
        def toRLPEncodable: RLPEncodeable =
          RLPList(RLPValue(blockHash.hash.toArray[Byte]), blockHash.number)
      extension (rlpEncodeable: RLPEncodeable)
        def toBlockHash: BlockHash = rlpEncodeable match
          case RLPList(RLPValue(hashBytes), RLPValue(numberBytes)) =>
            BlockHash(ByteString(hashBytes), ByteUtils.bytesToBigInt(numberBytes))
          case _ => throw new RuntimeException("Cannot decode BlockHash")

    case class NewBlockHashes(hashes: Seq[BlockHash]) extends Message:
      override def code: Int = Codes.NewBlockHashesCode
      override def toShortString: String = toString
      override def toString: String = s"NewBlockHashes { hashes: $hashes }"

    object NewBlockHashes:
      import BlockHash.*
      implicit class NewBlockHashesEnc(val underlyingMsg: NewBlockHashes)
          extends MessageSerializableImplicit[NewBlockHashes](underlyingMsg)
          with RLPSerializable:
        override def code: Int = Codes.NewBlockHashesCode
        override def toRLPEncodable: RLPEncodeable =
          RLPList(msg.hashes.map(_.toRLPEncodable)*)

      extension (bytes: Array[Byte])
        def toNewBlockHashes: NewBlockHashes = rawDecode(bytes) match
          case rlpList: RLPList => NewBlockHashes(rlpList.items.map(_.toBlockHash))
          case _                => throw new RuntimeException("Cannot decode NewBlockHashes")

  // ── SIGNED TRANSACTIONS ───────────────────────────────────────────────────────
  // Source: ETHPackets.SignedTransactions (full copy, standalone)

  object SignedTransactions:

    /** Legacy EIP-4844 blob-tx network wrapper: `[tx_payload, blobs, commitments, proofs]` — one KZG proof per blob. */
    private[messages] val BlobTxWrapperSizeEip4844: Int = 4

    /** EIP-7594 (PeerDAS, Osaka) blob-tx network wrapper: `[tx_payload, wrapper_version, blobs, commitments,
      * cell_proofs]` — an explicit version byte plus CELLS_PER_EXT_BLOB (128) cell proofs per blob instead of one proof
      * per blob.
      */
    private[messages] val BlobTxWrapperSizeEip7594: Int = 5

    /** The only wrapper version EIP-7594 defines. */
    private[messages] val BlobTxWrapperVersionEip7594: BigInt = BigInt(1)

    private[messages] def isBlobTxNetworkWrapperSize(size: Int): Boolean =
      size == BlobTxWrapperSizeEip4844 || size == BlobTxWrapperSizeEip7594

    /** Validate the EIP-7594 wrapper version byte. Fails loudly on anything other than `0x01`: an unknown wrapper
      * version means the blob/commitment/proof layout that follows is not the one we are about to parse, and accepting
      * it would let us re-broadcast a sidecar we never actually validated.
      */
    private[messages] def validateBlobTxWrapperVersion(versionField: RLPEncodeable): Unit =
      val version = versionField match
        case RLPValue(bs) => ByteUtils.bytesToBigInt(bs)
        case other =>
          throw new RuntimeException(
            s"Blob tx network wrapper version must be a scalar, got ${other.getClass.getSimpleName}"
          )
      if version != BlobTxWrapperVersionEip7594 then
        throw new RuntimeException(
          s"Unsupported blob tx network wrapper version $version (only $BlobTxWrapperVersionEip7594 is defined by EIP-7594)"
        )

    /** EIP-4844: a sidecar belongs to its tx only if commitment i hashes to the tx's versioned hash i —
      * `kzg_to_versioned_hash(c) = 0x01 || sha256(c)[1:]` — with one commitment per hash. A sidecar that fails this is
      * not the tx's sidecar at all, however well-formed, so the peer that sent it is faulty. This needs no KZG
      * arithmetic, and it holds whether or not the blobs themselves travel with the tx.
      */
    private[messages] def validateBlobCommitments(stx: SignedTransaction, commitmentsField: RLPEncodeable): Unit =
      val versionedHashes = stx.tx match
        case blobTx: BlobTransaction => blobTx.blobVersionedHashes.map(_.toArray)
        // EIP-8141 "Networking": only a frame tx with blob versioned hashes travels wrapped; one without uses the plain
        // payload, so a sidecar on it is not its sidecar (zero commitments would otherwise match zero hashes).
        case frameTx: FrameTransaction if frameTx.blobVersionedHashes.nonEmpty =>
          frameTx.blobVersionedHashes.map(_.toArray)
        case _: FrameTransaction =>
          throw new RuntimeException("Blob tx sidecar on a frame tx with no blob versioned hashes")
        case other => throw new RuntimeException(s"Blob tx sidecar on a ${other.getClass.getSimpleName}")
      val commitments = commitmentsField match
        case RLPList(items*) =>
          items.map {
            case RLPValue(commitment) => commitment
            case other => throw new RuntimeException(s"Blob tx sidecar commitment is not a byte string: $other")
          }
        case other => throw new RuntimeException(s"Blob tx sidecar commitments are not a list: $other")
      if commitments.size != versionedHashes.size then
        throw new RuntimeException(
          s"Blob tx sidecar has ${commitments.size} commitments for ${versionedHashes.size} versioned hashes"
        )
      commitments.zip(versionedHashes).zipWithIndex.foreach { case ((commitment, versionedHash), i) =>
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(commitment)
        hash(0) = 0x01 // VERSIONED_HASH_VERSION_KZG
        if !java.util.Arrays.equals(hash, versionedHash) then
          throw new RuntimeException(s"Blob tx sidecar commitment $i does not match versioned hash $i")
      }

    /** EIP-8141 "Networking": a frame tx with non-empty `blob_versioned_hashes` travels in PooledTransactions wrapped
      * per EIP-7594, `[tx_payload_body, wrapper_version, blobs, commitments, cell_proofs]`; the EIP names no EIP-4844
      * (4-item) form for it. Returns the wrapper when `outer` is one (the version validated), `None` when `outer` is a
      * plain payload. A frame payload's first item is `chain_id`, a scalar, so a list there is a wrapper; one of any
      * other size is malformed.
      *
      * The version must be the single byte `0x01`: go-ethereum decodes `wrapper_version` as a canonical uint8, so a
      * leading zero (`0x0001`) or `0x00` for zero is refused, and fukuii serves the network form it took byte for byte.
      * (Type 3's [[validateBlobTxWrapperVersion]] reads it as an integer and accepts `0x0001`; not changed here.)
      *
      * NOT VALIDATED HERE (the pool refuses a peer's whatever its sidecar): beyond the version, the wrapper's shape is
      * checked only by [[validateBlobCommitments]] (one commitment per versioned hash, each hashing to it). The number
      * of blobs (one per commitment, or none in eth/72's blob-less form), the number of cell proofs (128 per blob,
      * CELLS_PER_EXT_BLOB), the per-tx blob cap, and the KZG cell-proof check are not. For type 3 the pool does them
      * (`TxAdmission.peerSidecarRejection`, `PendingTransactionsManager.withValidSidecars`); both match
      * `BlobTransaction` only. `FrameTxBlobSidecarSpec` pins the gap. A blob-carrying type 6 submitted to this node is
      * checked in full at its admission (`TxAdmission.frameSidecarRejection`, B-901).
      */
    private[messages] def frameTxNetworkWrapper(outer: RLPList): Option[RLPList] =
      outer.items.headOption match
        case Some(_: RLPList) =>
          if outer.items.size != BlobTxWrapperSizeEip7594 then
            throw new RuntimeException(
              s"Frame tx network wrapper has ${outer.items.size} items; EIP-8141 wraps per EIP-7594 " +
                s"($BlobTxWrapperSizeEip7594: [tx, version, blobs, commitments, cell_proofs])"
            )
          outer.items(1) match
            case RLPValue(v) if v.length == 1 && v(0) == BlobTxWrapperVersionEip7594.toByte => Some(outer)
            case RLPValue(v) =>
              throw new RuntimeException(
                s"Frame tx network wrapper version must be the byte 0x01, got 0x${Hex.toHexString(v)}"
              )
            case other =>
              throw new RuntimeException(
                s"Frame tx network wrapper version must be a scalar, got ${other.getClass.getSimpleName}"
              )
        case _ => None

    /** The commitments item of an EIP-7594 wrapper `[tx, version, blobs, commitments, cell_proofs]`. */
    private[messages] val Eip7594CommitmentsIndex: Int = 3

    /** A transaction as one item of a transaction list (`Transactions`, `PooledTransactions`). EIP-2718: a typed tx is
      * a single RLP byte string holding `type || rlp(payload)`. A bare `PrefixedRLPEncodable` serializes as that
      * concatenation with no string header — fukuii's own decoder tolerates it, other clients reject it. BlockBody and
      * Block apply the same framing.
      */
    private[messages] def txListItem(stx: SignedTransaction): RLPEncodeable =
      stx.toRLPEncodable match
        case typed: PrefixedRLPEncodable => RLPValue(com.chipprbots.ethereum.rlp.encode(typed))
        case legacy                      => legacy

    /** A transaction's integer field, decoded as go-ethereum (and core-geth) decode the field's Go type: no leading
      * zero byte, the single byte 00 included (ErrCanonInt); `uint64` nonce and gas at most 8 bytes; `uint256.Int`
      * fields of blob and set-code transactions at most 32 bytes; `*big.Int` fields of the other types unbounded.
      */
    private def txInt(bytes: Array[Byte], field: String, maxBytes: Int): BigInt =
      CanonicalInt.decodeBytes(bytes, s"transaction $field", maxBytes)

    import CanonicalInt.{Uint64Bytes, Uint256Bytes, Unbounded}

    implicit class SignedTransactionEnc(val signedTx: SignedTransaction) extends RLPSerializable:
      override def toRLPEncodable: RLPEncodeable =
        val receivingAddressBytes = signedTx.tx.receivingAddress.map(_.toArray).getOrElse(Array.empty[Byte])
        // Every type but a frame transaction carries one outer ECDSA signature; a mismatched pair is a bug upstream.
        lazy val sig = signedTx.signature.ecdsa.getOrElse(
          throw new IllegalStateException(s"${signedTx.tx.getClass.getSimpleName} without an ECDSA signature")
        )
        signedTx.tx match
          case ft: FrameTransaction =>
            // EIP-8141: type 0x06, no outer signature
            PrefixedRLPEncodable(FrameTransaction.Type, FrameTransaction.payload(ft))
          case TransactionWithDynamicFee(
                chainId,
                nonce,
                maxPriorityFeePerGas,
                maxFeePerGas,
                gasLimit,
                _,
                value,
                payload,
                accessList
              ) =>
            PrefixedRLPEncodable(
              Transaction.Type02,
              RLPList(
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(chainId)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(nonce)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(maxPriorityFeePerGas)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(maxFeePerGas)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(gasLimit.value)),
                receivingAddressBytes,
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(value)),
                RLPValue(payload.toArray),
                toRlpList(accessList),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.v)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.r)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.s))
              )
            )
          case TransactionWithAccessList(chainId, nonce, gasPrice, gasLimit, _, value, payload, accessList) =>
            PrefixedRLPEncodable(
              Transaction.Type01,
              RLPList(
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(chainId)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(nonce)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(gasPrice.value)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(gasLimit.value)),
                receivingAddressBytes,
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(value)),
                RLPValue(payload.toArray),
                toRlpList(accessList),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.v)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.r)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.s))
              )
            )
          case BlobTransaction(
                chainId,
                nonce,
                maxPriorityFeePerGas,
                maxFeePerGas,
                gasLimit,
                _,
                value,
                payload,
                accessList,
                maxFeePerBlobGas,
                blobVersionedHashes
              ) =>
            PrefixedRLPEncodable(
              Transaction.Type03,
              RLPList(
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(chainId)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(nonce)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(maxPriorityFeePerGas)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(maxFeePerGas)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(gasLimit.value)),
                receivingAddressBytes,
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(value)),
                RLPValue(payload.toArray),
                toRlpList(accessList),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(maxFeePerBlobGas)),
                RLPList(blobVersionedHashes.map(h => RLPValue(h.value.toArray))*),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.v)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.r)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.s))
              )
            )
          case SetCodeTransaction(
                chainId,
                nonce,
                maxPriorityFeePerGas,
                maxFeePerGas,
                gasLimit,
                _,
                value,
                payload,
                accessList,
                authorizationList
              ) =>
            PrefixedRLPEncodable(
              Transaction.Type04,
              RLPList(
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(chainId)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(nonce)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(maxPriorityFeePerGas)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(maxFeePerGas)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(gasLimit.value)),
                receivingAddressBytes,
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(value)),
                RLPValue(payload.toArray),
                toRlpList(accessList),
                toRlpList(authorizationList),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.v)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.r)),
                RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.s))
              )
            )
          case LegacyTransaction(nonce, gasPrice, gasLimit, _, value, payload) =>
            RLPList(
              RLPValue(ByteUtils.bigIntToUnsignedByteArray(nonce)),
              RLPValue(ByteUtils.bigIntToUnsignedByteArray(gasPrice.value)),
              RLPValue(ByteUtils.bigIntToUnsignedByteArray(gasLimit.value)),
              receivingAddressBytes,
              RLPValue(ByteUtils.bigIntToUnsignedByteArray(value)),
              RLPValue(payload.toArray),
              RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.v)),
              RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.r)),
              RLPValue(ByteUtils.bigIntToUnsignedByteArray(sig.s))
            )

    // scalastyle:off method.length
    extension (rlpEncodeable: RLPEncodeable)
      def toSignedTransaction: SignedTransaction = rlpEncodeable match
        case PrefixedRLPEncodable(FrameTransaction.Type, payload) =>
          SignedTransaction(FrameTransaction.decode(payload))
        case PrefixedRLPEncodable(
              Transaction.Type04,
              RLPList(
                RLPValue(chainIdBytes),
                RLPValue(nonceBytes),
                RLPValue(maxPriorityFeePerGasBytes),
                RLPValue(maxFeePerGasBytes),
                RLPValue(gasLimitBytes),
                (receivingAddress: RLPValue),
                RLPValue(valueBytes),
                RLPValue(payloadBytes),
                (accessList: RLPList),
                (authorizationList: RLPList),
                RLPValue(pointSignBytes),
                RLPValue(signatureRandomBytes),
                RLPValue(signatureBytes)
              )
            ) =>
          SignedTransaction(
            SetCodeTransaction(
              txInt(chainIdBytes, "chainId", Uint256Bytes),
              txInt(nonceBytes, "nonce", Uint64Bytes),
              txInt(maxPriorityFeePerGasBytes, "maxPriorityFeePerGas", Uint256Bytes),
              txInt(maxFeePerGasBytes, "maxFeePerGas", Uint256Bytes),
              GasAmount(txInt(gasLimitBytes, "gasLimit", Uint64Bytes)),
              decodeTo(receivingAddress, creationAllowed = false),
              txInt(valueBytes, "value", Uint256Bytes),
              ByteString(payloadBytes),
              fromRlpList[AccessListItem](accessList).toList,
              fromRlpList[SetCodeAuthorization](authorizationList).toList
            ),
            ECDSASignature(
              txInt(signatureRandomBytes, "r", Uint256Bytes),
              txInt(signatureBytes, "s", Uint256Bytes),
              txInt(pointSignBytes, "v", Uint256Bytes)
            )
          )
        case PrefixedRLPEncodable(
              Transaction.Type03,
              RLPList(
                RLPValue(chainIdBytes),
                RLPValue(nonceBytes),
                RLPValue(maxPriorityFeePerGasBytes),
                RLPValue(maxFeePerGasBytes),
                RLPValue(gasLimitBytes),
                (receivingAddress: RLPValue),
                RLPValue(valueBytes),
                RLPValue(payloadBytes),
                (accessList: RLPList),
                RLPValue(maxFeePerBlobGasBytes),
                (blobVersionedHashes: RLPList),
                RLPValue(pointSignBytes),
                RLPValue(signatureRandomBytes),
                RLPValue(signatureBytes)
              )
            ) =>
          SignedTransaction(
            BlobTransaction(
              txInt(chainIdBytes, "chainId", Uint256Bytes),
              txInt(nonceBytes, "nonce", Uint64Bytes),
              txInt(maxPriorityFeePerGasBytes, "maxPriorityFeePerGas", Uint256Bytes),
              txInt(maxFeePerGasBytes, "maxFeePerGas", Uint256Bytes),
              GasAmount(txInt(gasLimitBytes, "gasLimit", Uint64Bytes)),
              decodeTo(receivingAddress, creationAllowed = false),
              txInt(valueBytes, "value", Uint256Bytes),
              ByteString(payloadBytes),
              fromRlpList[AccessListItem](accessList).toList,
              txInt(maxFeePerBlobGasBytes, "maxFeePerBlobGas", Uint256Bytes),
              blobVersionedHashes.items.map {
                // go-ethereum []common.Hash: exactly 32 bytes each
                case v: RLPValue if v.bytes.length == 32 => BlobVersionedHash(ByteString(v.bytes))
                case v: RLPValue =>
                  RLPException.decodeError("blob versioned hash", s"must be 32 bytes, got ${v.bytes.length}", List(v))
                case other => throw new RuntimeException(s"Expected RLPValue for blob versioned hash, got: $other")
              }.toList
            ),
            ECDSASignature(
              txInt(signatureRandomBytes, "r", Uint256Bytes),
              txInt(signatureBytes, "s", Uint256Bytes),
              txInt(pointSignBytes, "v", Uint256Bytes)
            )
          )
        case PrefixedRLPEncodable(
              Transaction.Type02,
              RLPList(
                RLPValue(chainIdBytes),
                RLPValue(nonceBytes),
                RLPValue(maxPriorityFeePerGasBytes),
                RLPValue(maxFeePerGasBytes),
                RLPValue(gasLimitBytes),
                (receivingAddress: RLPValue),
                RLPValue(valueBytes),
                RLPValue(payloadBytes),
                (accessList: RLPList),
                RLPValue(pointSignBytes),
                RLPValue(signatureRandomBytes),
                RLPValue(signatureBytes)
              )
            ) =>
          SignedTransaction(
            TransactionWithDynamicFee(
              txInt(chainIdBytes, "chainId", Unbounded),
              txInt(nonceBytes, "nonce", Uint64Bytes),
              txInt(maxPriorityFeePerGasBytes, "maxPriorityFeePerGas", Unbounded),
              txInt(maxFeePerGasBytes, "maxFeePerGas", Unbounded),
              GasAmount(txInt(gasLimitBytes, "gasLimit", Uint64Bytes)),
              decodeTo(receivingAddress, creationAllowed = true),
              txInt(valueBytes, "value", Unbounded),
              ByteString(payloadBytes),
              fromRlpList[AccessListItem](accessList).toList
            ),
            ECDSASignature(
              txInt(signatureRandomBytes, "r", Unbounded),
              txInt(signatureBytes, "s", Unbounded),
              txInt(pointSignBytes, "v", Unbounded)
            )
          )
        case PrefixedRLPEncodable(
              Transaction.Type01,
              RLPList(
                RLPValue(chainIdBytes),
                RLPValue(nonceBytes),
                RLPValue(gasPriceBytes),
                RLPValue(gasLimitBytes),
                (receivingAddress: RLPValue),
                RLPValue(valueBytes),
                RLPValue(payloadBytes),
                (accessList: RLPList),
                RLPValue(pointSignBytes),
                RLPValue(signatureRandomBytes),
                RLPValue(signatureBytes)
              )
            ) =>
          SignedTransaction(
            TransactionWithAccessList(
              txInt(chainIdBytes, "chainId", Unbounded),
              txInt(nonceBytes, "nonce", Uint64Bytes),
              GasPrice(txInt(gasPriceBytes, "gasPrice", Unbounded)),
              GasAmount(txInt(gasLimitBytes, "gasLimit", Uint64Bytes)),
              decodeTo(receivingAddress, creationAllowed = true),
              txInt(valueBytes, "value", Unbounded),
              ByteString(payloadBytes),
              fromRlpList[AccessListItem](accessList).toList
            ),
            ECDSASignature(
              txInt(signatureRandomBytes, "r", Unbounded),
              txInt(signatureBytes, "s", Unbounded),
              txInt(pointSignBytes, "v", Unbounded)
            )
          )
        case RLPList(
              RLPValue(nonceBytes),
              RLPValue(gasPriceBytes),
              RLPValue(gasLimitBytes),
              (receivingAddress: RLPValue),
              RLPValue(valueBytes),
              RLPValue(payloadBytes),
              RLPValue(pointSignBytes),
              RLPValue(signatureRandomBytes),
              RLPValue(signatureBytes)
            ) =>
          SignedTransaction(
            LegacyTransaction(
              txInt(nonceBytes, "nonce", Uint64Bytes),
              GasPrice(txInt(gasPriceBytes, "gasPrice", Unbounded)),
              GasAmount(txInt(gasLimitBytes, "gasLimit", Uint64Bytes)),
              decodeTo(receivingAddress, creationAllowed = true),
              txInt(valueBytes, "value", Unbounded),
              ByteString(payloadBytes)
            ),
            ECDSASignature(
              txInt(signatureRandomBytes, "r", Unbounded),
              txInt(signatureBytes, "s", Unbounded),
              txInt(pointSignBytes, "v", Unbounded)
            )
          )
        case _ => throw new RuntimeException("Cannot decode SignedTransaction")
    // scalastyle:on method.length

    extension (bytes: Array[Byte])
      def toSignedTransaction: SignedTransaction =
        // B-1155: no type byte to read. Refuse as the decoder refuses empty data, not by indexing past the end.
        if bytes.isEmpty then throw RLPException("data is too short")
        val first = bytes(0)
        (first match
          case FrameTransaction.Type => PrefixedRLPEncodable(FrameTransaction.Type, rawDecodeExact(bytes.tail))
          case Transaction.Type04    => PrefixedRLPEncodable(Transaction.Type04, rawDecodeExact(bytes.tail))
          case Transaction.Type03 =>
            rawDecodeExact(bytes.tail) match
              case outer: RLPList if isBlobTxNetworkWrapperSize(outer.items.size) =>
                outer.items.head match
                  case inner: RLPList =>
                    // Mirrors toSignedTransactionWithSidecar's wrapper handling: a 5-element
                    // wrapper is EIP-7594 and carries an explicit version byte at index 1 that
                    // must be validated, not silently accepted (same reasoning, same helper --
                    // see toSignedTransactionWithSidecar below for the full rationale).
                    if outer.items.size == BlobTxWrapperSizeEip7594 then validateBlobTxWrapperVersion(outer.items(1))
                    PrefixedRLPEncodable(Transaction.Type03, inner)
                  case _ => PrefixedRLPEncodable(Transaction.Type03, outer)
              case other => PrefixedRLPEncodable(Transaction.Type03, other)
          case Transaction.Type02 => PrefixedRLPEncodable(Transaction.Type02, rawDecodeExact(bytes.tail))
          case Transaction.Type01 => PrefixedRLPEncodable(Transaction.Type01, rawDecodeExact(bytes.tail))
          case _                  => rawDecodeExact(bytes)
        ).toSignedTransaction

      /** Decode a signed transaction, preserving raw bytes for network-wrapped EIP-4844 blob txs. Returns
        * (SignedTransaction, Some(rawBytes)) for Type-3 in network-wrapped form, else (stx, None).
        */
      def toSignedTransactionWithSidecar: (SignedTransaction, Option[Array[Byte]]) =
        if bytes.isEmpty then throw RLPException("data is too short") // B-1155, as in toSignedTransaction
        val first = bytes(0)
        first match
          case Transaction.Type03 =>
            val decoded = rawDecodeExact(bytes.tail)
            decoded match
              case outer: RLPList if isBlobTxNetworkWrapperSize(outer.items.size) =>
                outer.items.head match
                  case inner: RLPList =>
                    // A 5-element wrapper is EIP-7594 and carries an explicit version byte at
                    // index 1. Validate it: silently accepting an unknown wrapper version would
                    // admit a sidecar we cannot interpret (wrong proof count, wrong proof
                    // semantics) and propagate it to peers as if it were well-formed.
                    if outer.items.size == BlobTxWrapperSizeEip7594 then validateBlobTxWrapperVersion(outer.items(1))
                    val stx = PrefixedRLPEncodable(Transaction.Type03, inner).toSignedTransaction
                    (stx, Some(bytes))
                  case _ =>
                    (PrefixedRLPEncodable(Transaction.Type03, decoded).toSignedTransaction, None)
              case _ =>
                (PrefixedRLPEncodable(Transaction.Type03, decoded).toSignedTransaction, None)
          // EIP-8141 "Networking": a blob-carrying frame tx in its EIP-7594 network form (what is not validated yet,
          // for T088: frameTxNetworkWrapper). Only here, not in
          // toSignedTransaction: that one also decodes engine_newPayload's transactions and stored bodies, which carry
          // the plain payload, so a wrapped frame tx there stays undecodable. The commitments are checked here because
          // the check is also what refuses a wrapper on a frame tx with no blob versioned hashes.
          case FrameTransaction.Type =>
            rawDecodeExact(bytes.tail) match
              case outer: RLPList =>
                frameTxNetworkWrapper(outer) match
                  case Some(wrapper) =>
                    val stx = PrefixedRLPEncodable(FrameTransaction.Type, wrapper.items.head).toSignedTransaction
                    validateBlobCommitments(stx, wrapper.items(Eip7594CommitmentsIndex))
                    (stx, Some(bytes))
                  case None => (PrefixedRLPEncodable(FrameTransaction.Type, outer).toSignedTransaction, None)
              case other => (PrefixedRLPEncodable(FrameTransaction.Type, other).toSignedTransaction, None)
          case _ => (bytes.toSignedTransaction, None)

    implicit class SignedTransactionsEnc(val underlyingMsg: SignedTransactions)
        extends MessageSerializableImplicit[SignedTransactions](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.SignedTransactionsCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(msg.txs.map(txListItem)*)

    extension (bytes: Array[Byte])
      def toSignedTransactions: SignedTransactions = rawDecode(bytes) match
        case rlpList: RLPList =>
          import TypedTransaction.*
          SignedTransactions(rlpList.items.toTypedRLPEncodables.map(_.toSignedTransaction))
        case _ => throw new RuntimeException("Cannot decode SignedTransactions")

  case class SignedTransactions(txs: Seq[SignedTransaction]) extends Message:
    override def code: Int = Codes.SignedTransactionsCode
    override def toShortString: String = s"SignedTransactions { txs: ${txs.map(_.hash.toHex)} }"

  // ── NEW BLOCK ─────────────────────────────────────────────────────────────────
  // Source: ETHPackets.NewBlock

  object NewBlock:
    implicit class NewBlockEnc(val underlyingMsg: NewBlock)
        extends MessageSerializableImplicit[NewBlock](underlyingMsg)
        with RLPSerializable:
      import SignedTransactions.*
      override def code: Int = Codes.NewBlockCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        RLPList(
          RLPList(
            block.header.toRLPEncodable,
            // EIP-2718: a typed tx is one RLP byte string inside the list; geth and core-geth refuse the bare form.
            RLPList(block.body.transactionList.map(txListItem)*),
            RLPList(block.body.uncleNodesList.map(_.toRLPEncodable)*)
          ),
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(totalDifficulty))
        )

    extension (bytes: Array[Byte])
      def toNewBlock: NewBlock = rawDecode(bytes) match
        case RLPList(
              RLPList(blockHeader, transactionList: RLPList, uncleNodesList: RLPList),
              RLPValue(totalDifficultyBytes)
            ) =>
          import SignedTransactions.*
          import TypedTransaction.*
          // Interop (2026-11-30): `toTypedRLPEncodables` also accepts the bare `type || list` form that earlier
          // fukuii releases sent in NewBlock. Keep it for one release, then remove the bare-form branch.
          NewBlock(
            Block(
              blockHeader.toBlockHeader,
              BlockBody(
                transactionList.items.toTypedRLPEncodables.map(_.toSignedTransaction),
                uncleNodesList.items.map(_.toBlockHeader)
              )
            ),
            ByteUtils.bytesToBigInt(totalDifficultyBytes)
          )
        case _ => throw new RuntimeException("Cannot decode NewBlock")

  case class NewBlock(block: Block, totalDifficulty: BigInt) extends Message:
    override def code: Int = Codes.NewBlockCode
    override def toShortString: String =
      s"NewBlock { code: $code, block.header: ${block.header}, totalDifficulty: $totalDifficulty }"

  // ── GET BLOCK HEADERS ─────────────────────────────────────────────────────────
  // Source: ETH66.GetBlockHeaders

  object GetBlockHeaders:
    implicit class GetBlockHeadersEnc(val underlyingMsg: GetBlockHeaders)
        extends MessageSerializableImplicit[GetBlockHeaders](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetBlockHeadersCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        def num(b: BigInt): RLPValue = RLPValue(ByteUtils.bigIntToUnsignedByteArray(b))
        val reverseFlag: RLPValue =
          if reverse then RLPValue(Array[Byte](1.toByte)) else RLPValue(Array.emptyByteArray)
        val blockQuery = block match
          case Left(blockNumber) => RLPList(num(blockNumber), num(maxHeaders), num(skip), reverseFlag)
          case Right(blockHash)  => RLPList(RLPValue(blockHash.toArray[Byte]), num(maxHeaders), num(skip), reverseFlag)
        RLPList(num(requestId), blockQuery)

    extension (bytes: Array[Byte])
      def toGetBlockHeaders: GetBlockHeaders = rawDecode(bytes) match
        case RLPList(
              RLPValue(requestIdBytes),
              RLPList(block: RLPValue, RLPValue(maxHeadersBytes), RLPValue(skipBytes), RLPValue(reverseBytes))
            ) if block.bytes.length < 32 =>
          GetBlockHeaders(
            ByteUtils.bytesToBigInt(requestIdBytes),
            Left(ByteUtils.bytesToBigInt(block.bytes)),
            ByteUtils.bytesToBigInt(maxHeadersBytes),
            ByteUtils.bytesToBigInt(skipBytes),
            ByteUtils.bytesToBigInt(reverseBytes).toInt == 1
          )
        case RLPList(
              RLPValue(requestIdBytes),
              RLPList(block: RLPValue, RLPValue(maxHeadersBytes), RLPValue(skipBytes), RLPValue(reverseBytes))
            ) =>
          GetBlockHeaders(
            ByteUtils.bytesToBigInt(requestIdBytes),
            Right(ByteString(block.bytes)),
            ByteUtils.bytesToBigInt(maxHeadersBytes),
            ByteUtils.bytesToBigInt(skipBytes),
            ByteUtils.bytesToBigInt(reverseBytes).toInt == 1
          )
        case RLPList(RLPValue(blockBytes), RLPValue(maxHeadersBytes), RLPValue(skipBytes), RLPValue(reverseBytes))
            if blockBytes.length < 32 =>
          GetBlockHeaders(
            0,
            Left(ByteUtils.bytesToBigInt(blockBytes)),
            ByteUtils.bytesToBigInt(maxHeadersBytes),
            ByteUtils.bytesToBigInt(skipBytes),
            ByteUtils.bytesToBigInt(reverseBytes) == 1
          )
        case RLPList(RLPValue(blockBytes), RLPValue(maxHeadersBytes), RLPValue(skipBytes), RLPValue(reverseBytes)) =>
          GetBlockHeaders(
            0,
            Right(ByteString(blockBytes)),
            ByteUtils.bytesToBigInt(maxHeadersBytes),
            ByteUtils.bytesToBigInt(skipBytes),
            ByteUtils.bytesToBigInt(reverseBytes) == 1
          )
        case _ => throw new RuntimeException("Cannot decode GetBlockHeaders")

  case class GetBlockHeaders(
      requestId: BigInt,
      block: Either[BigInt, ByteString],
      maxHeaders: BigInt,
      skip: BigInt,
      reverse: Boolean
  ) extends Message
      with HasRequestId:
    override def code: Int = Codes.GetBlockHeadersCode
    override def toShortString: String =
      s"GetBlockHeaders { requestId: $requestId, block: ${block.fold(identity, h => Hex.toHexString(h.toArray))}, maxHeaders: $maxHeaders }"

  // ── BLOCK HEADERS ─────────────────────────────────────────────────────────────
  // Source: ETH66.BlockHeaders

  object BlockHeaders:
    implicit class BlockHeadersEnc(val underlyingMsg: BlockHeaders)
        extends MessageSerializableImplicit[BlockHeaders](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.BlockHeadersCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)),
          RLPList(msg.headers.map(_.toRLPEncodable)*)
        )

    extension (bytes: Array[Byte])
      def toBlockHeaders: BlockHeaders = rawDecode(bytes) match
        case rlpList: RLPList if rlpList.items.size == 2 =>
          rlpList.items match
            case Seq(RLPValue(requestIdBytes), headersList: RLPList) =>
              BlockHeaders(ByteUtils.bytesToBigInt(requestIdBytes), headersList.items.map(_.toBlockHeader))
            case _ => BlockHeaders(0, rlpList.items.map(_.toBlockHeader))
        case rlpList: RLPList => BlockHeaders(0, rlpList.items.map(_.toBlockHeader))
        case _                => throw new RuntimeException("Cannot decode BlockHeaders")

  case class BlockHeaders(requestId: BigInt, headers: Seq[BlockHeader]) extends Message with HasRequestId:
    val code: Int = Codes.BlockHeadersCode
    override def toShortString: String =
      s"BlockHeaders { requestId: $requestId, count: ${headers.size} }"

  // ── GET BLOCK BODIES ──────────────────────────────────────────────────────────
  // Source: ETH66.GetBlockBodies

  object GetBlockBodies:
    implicit class GetBlockBodiesEnc(val underlyingMsg: GetBlockBodies)
        extends MessageSerializableImplicit[GetBlockBodies](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetBlockBodiesCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)), toRlpList(msg.hashes))

    extension (bytes: Array[Byte])
      def toGetBlockBodies: GetBlockBodies = rawDecode(bytes) match
        case rlpList: RLPList if rlpList.items.size == 2 =>
          rlpList.items match
            case Seq(RLPValue(requestIdBytes), hashesList: RLPList) =>
              GetBlockBodies(ByteUtils.bytesToBigInt(requestIdBytes), fromRlpList[ByteString](hashesList))
            case _ => GetBlockBodies(0, fromRlpList[ByteString](rlpList))
        case rlpList: RLPList => GetBlockBodies(0, fromRlpList[ByteString](rlpList))
        case _                => throw new RuntimeException("Cannot decode GetBlockBodies")

  case class GetBlockBodies(requestId: BigInt, hashes: Seq[ByteString]) extends Message with HasRequestId:
    override def code: Int = Codes.GetBlockBodiesCode
    override def toShortString: String = s"GetBlockBodies { requestId: $requestId, count: ${hashes.size} }"

  // ── BLOCK BODIES ──────────────────────────────────────────────────────────────
  // Source: ETH66.BlockBodies

  object BlockBodies:
    implicit class BlockBodiesEnc(val underlyingMsg: BlockBodies)
        extends MessageSerializableImplicit[BlockBodies](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.BlockBodiesCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)),
          RLPList(msg.bodies.map(_.toRLPEncodable)*)
        )

    extension (bytes: Array[Byte])
      def toBlockBodies: BlockBodies = rawDecode(bytes) match
        case rlpList: RLPList if rlpList.items.size == 2 =>
          rlpList.items match
            case Seq(RLPValue(requestIdBytes), bodiesList: RLPList) =>
              BlockBodies(ByteUtils.bytesToBigInt(requestIdBytes), bodiesList.items.map(_.toBlockBody))
            case _ => BlockBodies(0, rlpList.items.map(_.toBlockBody))
        case rlpList: RLPList => BlockBodies(0, rlpList.items.map(_.toBlockBody))
        case _                => throw new RuntimeException("Cannot decode BlockBodies")

  case class BlockBodies(requestId: BigInt, bodies: Seq[BlockBody]) extends Message with HasRequestId:
    val code: Int = Codes.BlockBodiesCode
    override def toShortString: String =
      s"BlockBodies { requestId: $requestId, count: ${bodies.size} }"

  // ── NEW POOLED TRANSACTION HASHES ─────────────────────────────────────────────
  // Source: ETH67.NewPooledTransactionHashes (includes ETH65 backward-compat decode)

  object NewPooledTransactionHashes:
    implicit class NewPooledTransactionHashesEnc(val underlyingMsg: NewPooledTransactionHashes)
        extends MessageSerializableImplicit[NewPooledTransactionHashes](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.NewPooledTransactionHashesCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        RLPList(RLPValue(types.toArray), toRlpList(sizes), toRlpList(hashes))

    extension (bytes: Array[Byte])
      def toNewPooledTransactionHashes: NewPooledTransactionHashes =
        rawDecode(bytes) match
          case RLPList(RLPValue(typesBytes), sizesList: RLPList, hashesList: RLPList) =>
            NewPooledTransactionHashes(
              typesBytes.toSeq,
              fromRlpList[BigInt](sizesList),
              fromRlpList[ByteString](hashesList)
            )
          case rlpList: RLPList =>
            val hashes = fromRlpList[ByteString](rlpList)
            NewPooledTransactionHashes(Seq.fill(hashes.size)(0.toByte), Seq.fill(hashes.size)(BigInt(0)), hashes)
          case _ => throw new RuntimeException("Cannot decode NewPooledTransactionHashes")

  case class NewPooledTransactionHashes(types: Seq[Byte], sizes: Seq[BigInt], hashes: Seq[ByteString]) extends Message:
    require(types.size == sizes.size && sizes.size == hashes.size, "types, sizes, and hashes must have same length")
    override def code: Int = Codes.NewPooledTransactionHashesCode
    override def toShortString: String = s"NewPooledTransactionHashes { count: ${hashes.size} }"

  // ── GET POOLED TRANSACTIONS ───────────────────────────────────────────────────
  // Source: ETH66.GetPooledTransactions

  object GetPooledTransactions:
    implicit class GetPooledTransactionsEnc(val underlyingMsg: GetPooledTransactions)
        extends MessageSerializableImplicit[GetPooledTransactions](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetPooledTransactionsCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)), toRlpList(msg.txHashes))

    extension (bytes: Array[Byte])
      def toGetPooledTransactions: GetPooledTransactions = rawDecode(bytes) match
        case RLPList(RLPValue(requestIdBytes), rlpList: RLPList) =>
          GetPooledTransactions(ByteUtils.bytesToBigInt(requestIdBytes), fromRlpList[ByteString](rlpList))
        case _ => throw new RuntimeException("Cannot decode GetPooledTransactions")

  case class GetPooledTransactions(requestId: BigInt, txHashes: Seq[ByteString]) extends Message with HasRequestId:
    override def code: Int = Codes.GetPooledTransactionsCode
    override def toShortString: String = s"GetPooledTransactions { requestId: $requestId, count: ${txHashes.size} }"

  // ── POOLED TRANSACTIONS ───────────────────────────────────────────────────────
  // Source: ETH66.PooledTransactions

  object PooledTransactions:
    implicit class PooledTransactionsEnc(val underlyingMsg: PooledTransactions)
        extends MessageSerializableImplicit[PooledTransactions](underlyingMsg)
        with RLPSerializable:
      import SignedTransactions.*
      override def code: Int = Codes.PooledTransactionsCode
      override def toRLPEncodable: RLPEncodeable =
        val txItems: Seq[RLPEncodeable] = msg.txs.map { stx =>
          msg.blobTxRawBytes.get(stx.payloadHash.value) match
            // Already the network form, 0x03 || rlp([tx, blobs, commitments, proofs]); served verbatim.
            case Some(networkForm) => RLPValue(networkForm.toArray)
            case None              => txListItem(stx)
        }
        RLPList(RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)), RLPList(txItems*))

    extension (bytes: Array[Byte])
      def toPooledTransactions: PooledTransactions = rawDecode(bytes) match
        case RLPList(RLPValue(requestIdBytes), rlpList: RLPList) =>
          import SignedTransactions.*
          import TypedTransaction.*
          val typedItems = rlpList.items.toTypedRLPEncodables

          // A Type-03 (blob) tx item is network-wrapped -- sidecar present -- when its RLP list is
          // exactly the EIP-4844 (4: [tx, blobs, commitments, proofs]) or EIP-7594 (5: [tx,
          // version, blobs, commitments, cell_proofs]) shape AND the first element is itself a
          // list (the tx body), not a scalar. Any other shape -- in practice the bare ~14-field tx
          // body with no wrapper at all -- means the sidecar is genuinely ABSENT, which is a real
          // protocol violation distinct from "sidecar present, just in the newer wrapper". Both
          // passes below must agree on this predicate, which is why it is a single named check
          // instead of two copies: two copies is exactly how this file ended up accepting only
          // size==4 in one place while EIP-7594 sidecars are size==5.
          def isWrappedBlobBody(inner: RLPList): Boolean =
            isBlobTxNetworkWrapperSize(inner.items.size) && (inner.items.head match
              case _: RLPList => true
              case _          => false
            )

          typedItems.foreach {
            case PrefixedRLPEncodable(Transaction.Type03, inner: RLPList) =>
              if !isWrappedBlobBody(inner) then
                throw new RuntimeException("Blob tx in PooledTransactions missing sidecar (network wrapping required)")
              else if inner.items.size == BlobTxWrapperSizeEip7594 then
                // Present, but in the newer wrapper -- validate the version rather than silently
                // trusting a blob/commitment/proof layout we have not confirmed we can interpret.
                // Same helper toSignedTransactionWithSidecar/toSignedTransaction use; deliberately
                // a DIFFERENT failure (and message) from the "missing sidecar" branch above -- one
                // is "no sidecar was sent", the other is "a sidecar was sent, but we don't
                // understand its version" and callers must be able to tell those apart.
                validateBlobTxWrapperVersion(inner.items(1))
            case _ =>
          }
          val blobTxRawBytesBuilder = Map.newBuilder[ByteString, ByteString]
          val unwrappedItems = typedItems.map {
            case prefixed @ PrefixedRLPEncodable(Transaction.Type03, inner: RLPList) if isWrappedBlobBody(inner) =>
              val rawBytes = com.chipprbots.ethereum.rlp.encode(prefixed)
              val unwrapped = PrefixedRLPEncodable(Transaction.Type03, inner.items.head)
              val stx = unwrapped.toSignedTransaction
              // Commitments sit second from the end in both wrapper shapes (…, commitments, proofs).
              validateBlobCommitments(stx, inner.items(inner.items.size - 2))
              blobTxRawBytesBuilder += (stx.payloadHash.value -> ByteString(rawBytes))
              unwrapped
            // EIP-8141 "Networking": a frame tx with blob versioned hashes is wrapped per EIP-7594 and its commitments
            // are checked against its hashes, as a type-3 sidecar's are here. One without them is the plain payload; a
            // wrapper on it fails in validateBlobCommitments. Blob and cell-proof counts and the KZG proofs are NOT
            // checked yet: T088 (see frameTxNetworkWrapper).
            case prefixed @ PrefixedRLPEncodable(FrameTransaction.Type, outer: RLPList) =>
              frameTxNetworkWrapper(outer) match
                case Some(wrapper) =>
                  val unwrapped = PrefixedRLPEncodable(FrameTransaction.Type, wrapper.items.head)
                  val stx = unwrapped.toSignedTransaction
                  validateBlobCommitments(stx, wrapper.items(Eip7594CommitmentsIndex))
                  blobTxRawBytesBuilder += (stx.payloadHash.value -> ByteString(
                    com.chipprbots.ethereum.rlp.encode(prefixed)
                  ))
                  unwrapped
                case None =>
                  if Transaction.blobVersionedHashes(prefixed.toSignedTransaction.tx).nonEmpty then
                    throw new RuntimeException(
                      "Blob-carrying frame tx in PooledTransactions missing sidecar (network wrapping required)"
                    )
                  prefixed
            case other => other
          }
          val originalSizes = rlpList.items.map {
            case RLPValue(v) => v.length
            case rl: RLPList => com.chipprbots.ethereum.rlp.encode(rl).length
            case _           => 0
          }
          PooledTransactions(
            ByteUtils.bytesToBigInt(requestIdBytes),
            unwrappedItems.map(_.toSignedTransaction),
            originalSizes,
            blobTxRawBytesBuilder.result()
          )
        case _ => throw new RuntimeException("Cannot decode PooledTransactions")

  case class PooledTransactions(
      requestId: BigInt,
      txs: Seq[SignedTransaction],
      originalSizes: Seq[Int] = Seq.empty,
      blobTxRawBytes: Map[ByteString, ByteString] = Map.empty
  ) extends Message
      with HasRequestId:
    override def code: Int = Codes.PooledTransactionsCode
    override def toShortString: String = s"PooledTransactions { requestId: $requestId, count: ${txs.size} }"

  // ── GET RECEIPTS ──────────────────────────────────────────────────────────────
  // Source: ETH66.GetReceipts

  object GetReceipts:
    implicit class GetReceiptsEnc(val underlyingMsg: GetReceipts)
        extends MessageSerializableImplicit[GetReceipts](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetReceiptsCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)), toRlpList(msg.blockHashes))

    extension (bytes: Array[Byte])
      def toGetReceipts: GetReceipts = rawDecode(bytes) match
        case rlpList: RLPList if rlpList.items.size == 2 =>
          rlpList.items match
            case Seq(RLPValue(requestIdBytes), hashesList: RLPList) =>
              GetReceipts(ByteUtils.bytesToBigInt(requestIdBytes), fromRlpList[ByteString](hashesList))
            case _ => GetReceipts(0, fromRlpList[ByteString](rlpList))
        case rlpList: RLPList => GetReceipts(0, fromRlpList[ByteString](rlpList))
        case _                => throw new RuntimeException("Cannot decode GetReceipts")

  case class GetReceipts(requestId: BigInt, blockHashes: Seq[ByteString]) extends Message with HasRequestId:
    override def code: Int = Codes.GetReceiptsCode
    override def toShortString: String = s"GetReceipts { requestId: $requestId, count: ${blockHashes.size} }"

  /** ETH69 GetReceipts — same wire format as GetReceipts, distinct type so BlockchainHostActor can serve bloom-absent
    * Receipts69 in response (EIP-7642). ETH69MessageDecoder decodes GetReceiptsCode to this type.
    */
  object GetReceipts69:
    implicit class GetReceipts69Enc(val underlyingMsg: GetReceipts69)
        extends MessageSerializableImplicit[GetReceipts69](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetReceiptsCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)), toRlpList(msg.blockHashes))

    extension (bytes: Array[Byte])
      def toGetReceipts69: GetReceipts69 = rawDecode(bytes) match
        case rlpList: RLPList if rlpList.items.size == 2 =>
          rlpList.items match
            case Seq(RLPValue(requestIdBytes), hashesList: RLPList) =>
              GetReceipts69(ByteUtils.bytesToBigInt(requestIdBytes), fromRlpList[ByteString](hashesList))
            case _ => GetReceipts69(0, fromRlpList[ByteString](rlpList))
        case rlpList: RLPList => GetReceipts69(0, fromRlpList[ByteString](rlpList))
        case _                => throw new RuntimeException("Cannot decode GetReceipts69")

  case class GetReceipts69(requestId: BigInt, blockHashes: Seq[ByteString]) extends Message with HasRequestId:
    override def code: Int = Codes.GetReceiptsCode
    override def toShortString: String = s"GetReceipts69 { requestId: $requestId, count: ${blockHashes.size} }"

  // ── RECEIPT ENCODING IMPLICITS ────────────────────────────────────────────────
  // Inline log + receipt encoders so ETHPackets is standalone (no ETH63 import needed).
  // Used by BlockchainHostActor when serving receipts to ETH68 and ETH69 peers.

  /** RLP encoding for a single TxLogEntry. Same as ETH63.TxLogEntryImplicits.TxLogEntryEnc. */
  implicit class TxLogEntryRLPEnc(logEntry: TxLogEntry) extends RLPSerializable:
    override def toRLPEncodable: RLPEncodeable =
      RLPList(
        RLPValue(logEntry.loggerAddress.bytes.toArray[Byte]),
        RLPList(logEntry.logTopics.map(t => RLPValue(t.toArray[Byte]))*),
        RLPValue(logEntry.data.toArray[Byte])
      )

  private def receiptStateHash(r: Receipt): RLPEncodeable = r.postTransactionStateHash match
    case HashOutcome(hash) => RLPValue(hash.toArray[Byte])
    case SuccessOutcome    => 1.toByte
    case _                 => 0.toByte

  /** Encode a Receipt as one item of an eth/66-68 receipt list: `[postStateOrStatus, cumulativeGasUsed, bloom, logs]`,
    * and for a typed receipt, EIP-2718's `type || rlp(receipt)` held in ONE RLP byte string — as a typed tx is in a tx
    * list. A bare `PrefixedRLPEncodable` would serialize as that concatenation with no string header, which a reader
    * sees as a 1-byte string followed by a stray list: go-ethereum and core-geth reject it as a short typed receipt, so
    * they could not fetch the receipts of any block holding a typed tx from fukuii.
    */
  implicit class ReceiptBloomEnc(r: Receipt) extends RLPSerializable:
    override def toRLPEncodable: RLPEncodeable = r match
      // EIP-8141: the consensus encoding, `0x06 || rlp(ReceiptPayload)`, held in one byte string as other typed receipts.
      case fr: FrameTxReceipt =>
        RLPValue(
          com.chipprbots.ethereum.rlp.encode(
            PrefixedRLPEncodable(
              FrameTransaction.Type,
              com.chipprbots.ethereum.blockchain.sync.codec.ReceiptCodecs.frameTxReceiptPayload(fr)
            )
          )
        )
      case _ => nonFrame

    private def nonFrame: RLPEncodeable =
      val receipt = RLPList(
        receiptStateHash(r),
        RLPValue(ByteUtils.bigIntToUnsignedByteArray(r.cumulativeGasUsed)),
        RLPValue(r.logsBloomFilter.toArray),
        RLPList(r.logs.map(_.toRLPEncodable)*)
      )
      val txType = receiptTxType(r)
      if txType == 0 then receipt
      else RLPValue(com.chipprbots.ethereum.rlp.encode(PrefixedRLPEncodable(txType, receipt)))

  /** The EIP-2718 type of the transaction a receipt belongs to; 0 for a legacy receipt. */
  private def receiptTxType(r: Receipt): Byte = r match
    case _: LegacyReceipt  => 0
    case _: Type01Receipt  => Transaction.Type01
    case _: Type02Receipt  => Transaction.Type02
    case _: Type03Receipt  => Transaction.Type03
    case _: Type04Receipt  => Transaction.Type04
    case _: FrameTxReceipt => FrameTransaction.Type
    case other: TypedLegacyReceipt =>
      throw new IllegalArgumentException(s"No transaction type for receipt class ${other.getClass.getSimpleName}")

  /** Encode a Receipt in the eth/69 network form (EIP-7642), which eth/70-72 keep: `[txType, postStateOrStatus,
    * cumulativeGasUsed, logs]`. There is no bloom, and every receipt is a plain four-item list — a legacy receipt
    * carries type 0, and a typed receipt is NOT wrapped in its EIP-2718 type prefix the way it is on eth/68.
    * go-ethereum's decoder (eth/protocols/eth/receipt.go) rejects any other shape and hashes a rejected receipt as
    * absent, so a block's receipts come out with the wrong root.
    */
  implicit class ReceiptBloomFreeEnc(r: Receipt) extends RLPSerializable:
    override def toRLPEncodable: RLPEncodeable = r match
      // EIP-8141 "Networking": `[tx-type, cumulative-gas, payer, [[status, [execution, state], logs], ...]]`.
      case fr: FrameTxReceipt =>
        val payload = com.chipprbots.ethereum.blockchain.sync.codec.ReceiptCodecs.frameTxReceiptPayload(fr)
        RLPList((RLPValue(Array(FrameTransaction.Type)) +: payload.items)*)
      case _ =>
        RLPList(
          receiptTxType(r),
          receiptStateHash(r),
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(r.cumulativeGasUsed)),
          RLPList(r.logs.map(_.toRLPEncodable)*)
        )

  // ── RECEIPTS — version-suffixed: EIP-7642 removes bloom in ETH69 ─────────────
  //
  // Reference: Reth receipts.rs: Receipts / Receipts69
  //            Nethermind: ReceiptsMessage.cs (V63+) / ReceiptsMessage69.cs (V69/)
  //            Erigon handlers.go: if isEth69 { EncodeRLP69(buf) }
  //
  // Wire format difference:
  //   ETH68: [requestId, [[stateHash, gasUsed, logsBloom, [logs]], ...]]
  //   ETH69: [requestId, [[txType, stateHash, gasUsed, [logs]], ...]]  ← tx type first, no bloom (EIP-7642)

  /** ETH68 receipts: bloom-inclusive. Source: ETH66.Receipts + ETH63.ReceiptEnc. */
  object Receipts68:
    implicit class Receipts68Enc(val underlyingMsg: Receipts68)
        extends MessageSerializableImplicit[Receipts68](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.ReceiptsCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)), msg.receiptsForBlocks)

    extension (bytes: Array[Byte])
      def toReceipts68: Receipts68 = rawDecode(bytes) match
        case rlpList: RLPList if rlpList.items.size == 2 =>
          rlpList.items match
            case Seq(RLPValue(requestIdBytes), receiptsList: RLPList) =>
              Receipts68(ByteUtils.bytesToBigInt(requestIdBytes), receiptsList)
            case _ => Receipts68(0, rlpList)
        case rlpList: RLPList => Receipts68(0, rlpList)
        case _                => throw new RuntimeException("Cannot decode Receipts68")

  case class Receipts68(requestId: BigInt, receiptsForBlocks: RLPList) extends Message with HasRequestId:
    override def code: Int = Codes.ReceiptsCode
    override def toShortString: String =
      s"Receipts68 { requestId: $requestId, blocks: ${receiptsForBlocks.items.size} }"

  /** ETH69 receipts: bloom-ABSENT (EIP-7642). NEW — no equivalent in current Fukuii.
    *
    * ETH69MessageDecoder previously used ETH66.Receipts (bloom-inclusive) — protocol violation. Using Receipts69 here
    * is the fix.
    */
  object Receipts69:
    implicit class Receipts69Enc(val underlyingMsg: Receipts69)
        extends MessageSerializableImplicit[Receipts69](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.ReceiptsCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)), msg.receiptsForBlocks)

    extension (bytes: Array[Byte])
      def toReceipts69: Receipts69 = rawDecode(bytes) match
        case rlpList: RLPList if rlpList.items.size == 2 =>
          rlpList.items match
            case Seq(RLPValue(requestIdBytes), receiptsList: RLPList) =>
              Receipts69(ByteUtils.bytesToBigInt(requestIdBytes), receiptsList)
            case _ => Receipts69(0, rlpList)
        case rlpList: RLPList => Receipts69(0, rlpList)
        case _                => throw new RuntimeException("Cannot decode Receipts69")

  case class Receipts69(requestId: BigInt, receiptsForBlocks: RLPList) extends Message with HasRequestId:
    override def code: Int = Codes.ReceiptsCode
    override def toShortString: String =
      s"Receipts69 { requestId: $requestId, blocks: ${receiptsForBlocks.items.size} }"

  // ── ETH70 RECEIPTS — partial delivery (EIP-7706) ─────────────────────────────
  //
  // ETH70 adds two fields enabling chunked receipt delivery for large blocks:
  //   Server: can truncate at the 2 MiB soft limit and set LastBlockIncomplete=true
  //   Client: can retry with FirstBlockReceiptIndex to skip already-received receipts
  //
  // Wire format:
  //   GetReceipts70: [requestId, firstBlockReceiptIndex, [blockHashes]]
  //   Receipts70:    [requestId, lastBlockIncomplete, [[receipts...], ...]]
  //
  // Reference: go-ethereum eth/protocols/eth/protocol.go GetReceiptsPacket70 / ReceiptsPacket70

  /** ETH70 GetReceipts — adds firstBlockReceiptIndex for partial receipt resume. */
  object GetReceipts70:
    implicit class GetReceipts70Enc(val underlyingMsg: GetReceipts70)
        extends MessageSerializableImplicit[GetReceipts70](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetReceiptsCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)),
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.firstBlockReceiptIndex)),
          toRlpList(msg.blockHashes)
        )

    extension (bytes: Array[Byte])
      def toGetReceipts70: GetReceipts70 = rawDecode(bytes) match
        case RLPList(RLPValue(requestIdBytes), RLPValue(firstBlockBytes), hashesList: RLPList) =>
          GetReceipts70(
            ByteUtils.bytesToBigInt(requestIdBytes),
            ByteUtils.bytesToBigInt(firstBlockBytes).toLong,
            fromRlpList[ByteString](hashesList)
          )
        case _ => throw new RuntimeException("Cannot decode GetReceipts70")

  case class GetReceipts70(requestId: BigInt, firstBlockReceiptIndex: Long, blockHashes: Seq[ByteString])
      extends Message
      with HasRequestId:
    override def code: Int = Codes.GetReceiptsCode
    override def toShortString: String =
      s"GetReceipts70 { requestId: $requestId, firstBlockReceiptIndex: $firstBlockReceiptIndex, count: ${blockHashes.size} }"

  /** ETH70 Receipts — adds lastBlockIncomplete flag for partial receipt responses. */
  object Receipts70:
    implicit class Receipts70Enc(val underlyingMsg: Receipts70)
        extends MessageSerializableImplicit[Receipts70](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.ReceiptsCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)),
          if msg.lastBlockIncomplete then RLPValue(Array[Byte](1)) else RLPValue(Array.emptyByteArray),
          msg.receiptsForBlocks
        )

    extension (bytes: Array[Byte])
      def toReceipts70: Receipts70 = rawDecode(bytes) match
        case RLPList(RLPValue(requestIdBytes), RLPValue(lastBlockBytes), receiptsList: RLPList) =>
          Receipts70(
            ByteUtils.bytesToBigInt(requestIdBytes),
            lastBlockBytes.nonEmpty && lastBlockBytes(0) != 0,
            receiptsList
          )
        case _ => throw new RuntimeException("Cannot decode Receipts70")

  case class Receipts70(requestId: BigInt, lastBlockIncomplete: Boolean, receiptsForBlocks: RLPList)
      extends Message
      with HasRequestId:
    override def code: Int = Codes.ReceiptsCode
    override def toShortString: String =
      s"Receipts70 { requestId: $requestId, lastBlockIncomplete: $lastBlockIncomplete, blocks: ${receiptsForBlocks.items.size} }"

  // ── ETH69+ NEW MESSAGES ───────────────────────────────────────────────────────
  // Source: ETH69.BlockRangeUpdate

  object BlockRangeUpdate:
    implicit class BlockRangeUpdateEnc(val underlyingMsg: BlockRangeUpdate)
        extends MessageSerializableImplicit[BlockRangeUpdate](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.BlockRangeUpdateCode
      override def toRLPEncodable: RLPEncodeable = RLPList(
        RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.earliestBlock)),
        RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.latestBlock)),
        RLPValue(msg.latestBlockHash.toArray[Byte])
      )

    extension (bytes: Array[Byte])
      def toBlockRangeUpdate: BlockRangeUpdate = rawDecode(bytes) match
        case RLPList(
              RLPValue(earliestBlockBytes),
              RLPValue(latestBlockBytes),
              RLPValue(latestBlockHashBytes)
            ) =>
          BlockRangeUpdate(
            ByteUtils.bytesToBigInt(earliestBlockBytes),
            ByteUtils.bytesToBigInt(latestBlockBytes),
            ByteString(latestBlockHashBytes)
          )
        case other => throw new RuntimeException(s"Cannot decode BlockRangeUpdate from: $other")

  case class BlockRangeUpdate(earliestBlock: BigInt, latestBlock: BigInt, latestBlockHash: ByteString) extends Message:
    override val code: Int = Codes.BlockRangeUpdateCode
    override def toShortString: String = s"BlockRangeUpdate(earliest=$earliestBlock, latest=$latestBlock)"

  // ── ETH71 BLOCK ACCESS LISTS (EIP-8159) ───────────────────────────────────────
  //
  // Wire: GetBlockAccessLists: [requestId, [blockHashes]]
  //       BlockAccessLists:    [requestId, [entry, ...]]  — one entry per requested hash, in order.
  //       An unavailable BAL is the RLP empty string (0x80) — never a skipped position, since an
  //       empty LIST is itself a valid (empty) access list and must stay distinguishable from
  //       "we don't have one". Entries are raw RLPEncodeable (same passthrough pattern as
  //       Receipts68.receiptsForBlocks): BlockchainHostActor serves each stored EIP-7928 list as the
  //       RLP it was stored as, byte for byte, and 0x80 for a block it holds no list for.
  //
  // Reference: go-ethereum eth/protocols/eth/protocol.go GetBlockAccessListsPacket / BlockAccessListPacket

  object GetBlockAccessLists:
    implicit class GetBlockAccessListsEnc(val underlyingMsg: GetBlockAccessLists)
        extends MessageSerializableImplicit[GetBlockAccessLists](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetBlockAccessListsCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)),
          toRlpList(msg.blockHashes)
        )

    extension (bytes: Array[Byte])
      def toGetBlockAccessLists: GetBlockAccessLists = rawDecode(bytes) match
        case RLPList(RLPValue(requestIdBytes), hashesList: RLPList) =>
          GetBlockAccessLists(ByteUtils.bytesToBigInt(requestIdBytes), fromRlpList[ByteString](hashesList))
        case other =>
          throw new RuntimeException(s"Cannot decode GetBlockAccessLists. Expected RLPList[2], got: $other")

  case class GetBlockAccessLists(requestId: BigInt, blockHashes: Seq[ByteString]) extends Message with HasRequestId:
    override def code: Int = Codes.GetBlockAccessListsCode
    override def toShortString: String =
      s"GetBlockAccessLists { requestId: $requestId, count: ${blockHashes.size} }"

  object BlockAccessLists:
    implicit class BlockAccessListsEnc(val underlyingMsg: BlockAccessLists)
        extends MessageSerializableImplicit[BlockAccessLists](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.BlockAccessListsCode
      override def toRLPEncodable: RLPEncodeable =
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(msg.requestId)),
          RLPList(msg.entries*)
        )

    extension (bytes: Array[Byte])
      def toBlockAccessLists: BlockAccessLists = rawDecode(bytes) match
        case RLPList(RLPValue(requestIdBytes), entriesList: RLPList) =>
          BlockAccessLists(ByteUtils.bytesToBigInt(requestIdBytes), entriesList.items)
        case other =>
          throw new RuntimeException(s"Cannot decode BlockAccessLists. Expected RLPList[2], got: $other")

  case class BlockAccessLists(requestId: BigInt, entries: Seq[RLPEncodeable]) extends Message with HasRequestId:
    override def code: Int = Codes.BlockAccessListsCode
    override def toShortString: String = s"BlockAccessLists { requestId: $requestId, entries: ${entries.size} }"

  // ── ETH72 CELLS (EIP-8070) ─────────────────────────────────────────────────────
  //
  // PeerDAS cell exchange for blob transactions. `mask` is a 16-byte custody bitmap
  // (go-ethereum `types.CustodyBitmap`, a fixed [16]byte — RLP-encodes as a plain byte string,
  // same as any other fixed-size hash field; no custom codec needed). Each cell is a fixed
  // 2048-byte KZG cell (go-ethereum `kzg4844.Cell`).
  //
  // Wire: GetCells: [requestId, [hashes], mask]
  //       Cells:    [requestId, [hashes], [[cell, ...], ...], mask]  — outer list is per-hash,
  //                 inner list is that hash's cells. `hashes`/`cells` may be a SUBSET of the
  //                 request: go-ethereum's answerGetCells (handlers.go) simply omits any hash it
  //                 has no cell data for — unlike GetBlockAccessLists, there is no positional
  //                 empty-entry sentinel here. BlockchainHostActor answers from the pool's whole sidecars
  //                 (BlobCells.answer) and leaves out any tx it holds no blobs of.
  //
  // Reference: go-ethereum eth/protocols/eth/protocol.go GetCellsRequestPacket / CellsPacket

  object GetCells:
    implicit class GetCellsEnc(val underlyingMsg: GetCells)
        extends MessageSerializableImplicit[GetCells](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetCellsCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          toRlpList(hashes),
          RLPValue(mask.toArray[Byte])
        )

    extension (bytes: Array[Byte])
      def toGetCells: GetCells = rawDecode(bytes) match
        case RLPList(RLPValue(requestIdBytes), hashesList: RLPList, RLPValue(maskBytes)) =>
          GetCells(ByteUtils.bytesToBigInt(requestIdBytes), fromRlpList[ByteString](hashesList), ByteString(maskBytes))
        case other =>
          throw new RuntimeException(s"Cannot decode GetCells. Expected RLPList[3], got: $other")

  case class GetCells(requestId: BigInt, hashes: Seq[ByteString], mask: ByteString) extends Message with HasRequestId:
    override def code: Int = Codes.GetCellsCode
    override def toShortString: String = s"GetCells { requestId: $requestId, hashes: ${hashes.size} }"

  object Cells:
    implicit class CellsEnc(val underlyingMsg: Cells)
        extends MessageSerializableImplicit[Cells](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.CellsCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          toRlpList(hashes),
          RLPList(cells.map(perHash => RLPList(perHash.map(c => RLPValue(c.toArray[Byte]))*))*),
          RLPValue(mask.toArray[Byte])
        )

    extension (bytes: Array[Byte])
      def toCells: Cells = rawDecode(bytes) match
        case RLPList(RLPValue(requestIdBytes), hashesList: RLPList, cellsList: RLPList, RLPValue(maskBytes)) =>
          val hashes = fromRlpList[ByteString](hashesList)
          val cells = cellsList.items.map {
            case perHash: RLPList =>
              perHash.items.map {
                case RLPValue(cellBytes) => ByteString(cellBytes)
                case other =>
                  throw new RuntimeException(s"Cannot decode cell. Expected RLPValue, got: $other")
              }
            case other =>
              throw new RuntimeException(s"Cannot decode per-hash cell list. Expected RLPList, got: $other")
          }
          Cells(ByteUtils.bytesToBigInt(requestIdBytes), hashes, cells, ByteString(maskBytes))
        case other =>
          throw new RuntimeException(s"Cannot decode Cells. Expected RLPList[4], got: $other")

  case class Cells(requestId: BigInt, hashes: Seq[ByteString], cells: Seq[Seq[ByteString]], mask: ByteString)
      extends Message
      with HasRequestId:
    override def code: Int = Codes.CellsCode
    override def toShortString: String = s"Cells { requestId: $requestId, hashes: ${hashes.size} }"

  // ── ETH72 NEW POOLED TRANSACTION HASHES (4-field, adds custody Mask) ─────────────
  //
  // ETH72 (EIP-8070) replaces the 3-field ETH68+ announcement (types, sizes, hashes) with a
  // 4-field form carrying the announcing peer's own PeerDAS custody bitmap. Same wire CODE as
  // the 3-field form (NewPooledTransactionHashesCode) — the two shapes are distinguished purely
  // by the negotiated protocol version, per go-ethereum's `eth71`/`eth72` handler-map split
  // (handleNewPooledTransactionHashes vs handleNewPooledTransactionHashes72). ETH72MessageDecoder
  // uses this type exclusively; ETH68-71 keep using the plain `NewPooledTransactionHashes` above.
  //
  // Wire: [types, sizes, [hashes], mask]
  //
  // Outbound (PendingTransactionsManager): a message that announces a blob tx carries the all-ones mask
  // (BlobCells.AllMask) because the pool holds every blob tx whole, so it is a provider for each; any other message
  // carries NoCustody, which a recipient ignores. Inbound, only an announcer with the all-ones mask is asked for a blob
  // tx: this node fetches blob txs in full and keeps no partial sidecar.

  object NewPooledTransactionHashes72:
    /** All-zero cell mask, for an announcement that carries no blob tx: the field is still 16 bytes, and the recipient
      * ignores it (EIP-8070). An announcement of a blob tx carries `BlobCells.AllMask`.
      */
    val NoCustody: ByteString = ByteString(new Array[Byte](16))

    implicit class NewPooledTransactionHashes72Enc(val underlyingMsg: NewPooledTransactionHashes72)
        extends MessageSerializableImplicit[NewPooledTransactionHashes72](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.NewPooledTransactionHashesCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        RLPList(RLPValue(types.toArray), toRlpList(sizes), toRlpList(hashes), RLPValue(mask.toArray[Byte]))

    extension (bytes: Array[Byte])
      def toNewPooledTransactionHashes72: NewPooledTransactionHashes72 =
        rawDecode(bytes) match
          case RLPList(RLPValue(typesBytes), sizesList: RLPList, hashesList: RLPList, RLPValue(maskBytes)) =>
            NewPooledTransactionHashes72(
              typesBytes.toSeq,
              fromRlpList[BigInt](sizesList),
              fromRlpList[ByteString](hashesList),
              ByteString(maskBytes)
            )
          case other =>
            // No legacy-format fallback here (unlike the ETH65-compat branch in the plain
            // NewPooledTransactionHashes decoder): a peer that negotiated ETH72 and sends a
            // non-4-field announcement is sending a shape ETH72 does not define. Coercing it
            // would either silently fabricate a mask/types/sizes the peer never sent, or (for a
            // 3-field arrival) misparse the 3rd element as something it structurally isn't. Hard
            // failure here is what actually happens: ETHPackets.toNewPooledTransactionHashes's
            // own generic fallback throws `RLPException("src is not an RLPValue")` on a 4-field
            // input for the same reason — see hive-failure-inventory.md "the eth/72 announcement
            // shape".
            throw new RuntimeException(
              s"Cannot decode NewPooledTransactionHashes72. Expected RLPList[4] with structure " +
                s"[types, sizes, hashes, mask], got: $other"
            )

  case class NewPooledTransactionHashes72(
      types: Seq[Byte],
      sizes: Seq[BigInt],
      hashes: Seq[ByteString],
      mask: ByteString
  ) extends Message:
    require(types.size == sizes.size && sizes.size == hashes.size, "types, sizes, and hashes must have same length")
    override def code: Int = Codes.NewPooledTransactionHashesCode
    override def toShortString: String = s"NewPooledTransactionHashes72 { count: ${hashes.size} }"
