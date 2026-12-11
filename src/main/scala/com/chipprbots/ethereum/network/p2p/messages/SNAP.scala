package com.chipprbots.ethereum.network.p2p.messages

import org.apache.pekko.util.ByteString

import com.chipprbots.ethereum.domain.Account
import com.chipprbots.ethereum.domain.Account.*
import com.chipprbots.ethereum.network.p2p.Message
import com.chipprbots.ethereum.network.p2p.MessageSerializableImplicit
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.utils.ByteStringUtils.toHex
import com.chipprbots.ethereum.utils.ByteUtils

/** SNAP/1 protocol messages
  *
  * The SNAP protocol is a dependent satellite protocol of ETH that enables efficient state synchronization by
  * downloading account and storage ranges without intermediate Merkle trie nodes.
  *
  * See: https://github.com/ethereum/network-specs/blob/master/execution/snap.md
  *
  * Message codes: SNAP defines relative codes 0x00-0x07 per the spec. On the wire, each capability occupies a
  * contiguous block allocated by Hello capability order. For ETH+SNAP peers, SNAP starts right after ETH's code range.
  * Wire offsets therefore depend on the negotiated ETH version: ETH/66-68 reserve 17 codes (0x10-0x20), ETH/69 reserves
  * 18 (0x10-0x21 including BlockRangeUpdate at rel 0x11). Peer SNAP wire base is computed in RLPxConnectionHandler
  * based on negotiated eth cap.
  *
  * Canonical codes (internal to this codebase) live at 0x30-0x37. The 0x30 offset leaves room for ETH/69's full range
  * AND avoids a historical collision with ETH/69's BlockRangeUpdate (canonical 0x10+0x11 = 0x21), which would have
  * aliased onto the old SnapProtocolOffset=0x21 and caused SNAP's GetAccountRange to decode as BlockRangeUpdate.
  */
object SNAP:

  /** Canonical SNAP offset used by this codebase's decoder chain. */
  // Canonical SNAP offset. Must leave room for the largest ETH protocol version's
  // message set — ETH/66-68 use 17 codes (0x10..0x20), ETH/69 uses 18 (adds
  // BlockRangeUpdate at 0x11 canonical). If the SNAP base sits at 0x21, SNAP's
  // GetAccountRange (rel 0x00) collides with ETH/69's BlockRangeUpdate (0x10 + 0x11)
  // in our canonical decoder chain. Offset 0x30 keeps SNAP comfortably clear and
  // leaves slack for any future ETH extensions.
  val SnapProtocolOffset = 0x30

  /** Message codes for SNAP/1 protocol
    *
    * These are the actual wire protocol codes used for SNAP messages. While the SNAP spec documents these as 0x00-0x07
    * (relative to the protocol), on the wire they must be offset to follow ETH protocol messages.
    */
  object Codes:
    val GetAccountRangeCode: Int = SnapProtocolOffset + 0x00 // 0x30
    val AccountRangeCode: Int = SnapProtocolOffset + 0x01 // 0x31
    val GetStorageRangesCode: Int = SnapProtocolOffset + 0x02 // 0x32
    val StorageRangesCode: Int = SnapProtocolOffset + 0x03 // 0x33
    val GetByteCodesCode: Int = SnapProtocolOffset + 0x04 // 0x34
    val ByteCodesCode: Int = SnapProtocolOffset + 0x05 // 0x35
    val GetTrieNodesCode: Int = SnapProtocolOffset + 0x06 // 0x36
    val TrieNodesCode: Int = SnapProtocolOffset + 0x07 // 0x37
    // snap/2 (EIP-8189): replaces trie-node healing with BAL-based state catch-up.
    // Adds GetAccessLists/AccessLists; snap/2 also DROPS GetTrieNodes/TrieNodes from its
    // handler set (SNAP2MessageDecoder has no case for those two codes — see MessageDecoders.scala).
    val GetAccessListsCode: Int = SnapProtocolOffset + 0x08 // 0x38
    val AccessListsCode: Int = SnapProtocolOffset + 0x09 // 0x39

  /** GetAccountRange message (0x00)
    *
    * Request for a range of accounts from a given account trie.
    *
    * @param requestId
    *   Request ID to match up responses
    * @param rootHash
    *   Root hash of the account trie to serve
    * @param startingHash
    *   Account hash of the first to retrieve
    * @param limitHash
    *   Account hash after which to stop serving data
    * @param responseBytes
    *   Soft limit at which to stop returning data
    */
  case class GetAccountRange(
      requestId: BigInt,
      rootHash: ByteString,
      startingHash: ByteString,
      limitHash: ByteString,
      responseBytes: BigInt
  ) extends Message:
    override def code: Int = Codes.GetAccountRangeCode
    override def toShortString: String =
      s"GetAccountRange(reqId=$requestId, root=${rootHash.take(4).toHex}, start=${startingHash.take(4).toHex}, limit=${limitHash.take(4).toHex}, bytes=$responseBytes)"

  object GetAccountRange:
    implicit class GetAccountRangeEnc(val underlyingMsg: GetAccountRange)
        extends MessageSerializableImplicit[GetAccountRange](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetAccountRangeCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          RLPValue(rootHash.toArray[Byte]),
          RLPValue(startingHash.toArray[Byte]),
          RLPValue(limitHash.toArray[Byte]),
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(responseBytes))
        )

    extension (bytes: Array[Byte])
      def toGetAccountRange: GetAccountRange = rawDecode(bytes) match
        case RLPList(
              RLPValue(requestIdBytes),
              RLPValue(rootHashBytes),
              RLPValue(startingHashBytes),
              RLPValue(limitHashBytes),
              RLPValue(responseBytesBytes)
            ) =>
          GetAccountRange(
            ByteUtils.bytesToBigInt(requestIdBytes),
            ByteString(rootHashBytes),
            ByteString(startingHashBytes),
            ByteString(limitHashBytes),
            ByteUtils.bytesToBigInt(responseBytesBytes)
          )
        case rlpList: RLPList =>
          throw new RuntimeException(
            s"Cannot decode GetAccountRange. Expected RLPList[5] with structure " +
              s"[requestId, rootHash, startingHash, limitHash, responseBytes], " +
              s"but got RLPList[${rlpList.items.size}]"
          )
        case other =>
          throw new RuntimeException(
            s"Cannot decode GetAccountRange. Expected RLPList, got: ${other.getClass.getSimpleName}"
          )

  /** AccountRange message (0x01)
    *
    * Response containing consecutive accounts and Merkle proofs for the range.
    *
    * @param requestId
    *   ID of the request this is a response for
    * @param accounts
    *   List of consecutive accounts from the trie (account hash -> account body)
    * @param proof
    *   List of trie nodes proving the account range
    */
  case class AccountRange(
      requestId: BigInt,
      accounts: Seq[(ByteString, Account)], // (accountHash, accountBody)
      proof: Seq[ByteString]
  ) extends Message:
    override def code: Int = Codes.AccountRangeCode
    override def toShortString: String =
      s"AccountRange(reqId=$requestId, accounts=${accounts.size}, proofNodes=${proof.size})"

  object AccountRange:

    implicit class AccountRangeEnc(val underlyingMsg: AccountRange)
        extends MessageSerializableImplicit[AccountRange](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.AccountRangeCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        // Per geth's snap protocol: encode each account body in SLIM format
        // (storageRoot/codeHash empty when default). Saves ~64 bytes per EOA — critical
        // for byte-budget-constrained responses. Decoder normalises empties back to
        // canonical defaults so round-trips are lossless.
        val accountsList = accounts.map { case (hash, account) =>
          val slimRlp = com.chipprbots.ethereum.network.snapserver.SnapServer.toSlimAccountRlp(account)
          RLPList(
            RLPValue(hash.toArray[Byte]),
            slimRlp
          )
        }
        val proofList = proof.map(p => RLPValue(p.toArray[Byte]))

        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          RLPList(accountsList*),
          RLPList(proofList*)
        )

    extension (bytes: Array[Byte])
      def toAccountRange: AccountRange = rawDecode(bytes) match
        case RLPList(
              RLPValue(requestIdBytes),
              accountsList: RLPList,
              proofList: RLPList
            ) =>
          val accounts = accountsList.items.toVector.map {
            case RLPList(RLPValue(hashBytes), accountRLP: RLPEncodeable) =>
              val hash = ByteString(hashBytes)
              val account = rlp.encode(accountRLP).toAccount
              (hash, account)
            case other =>
              throw new RuntimeException(
                s"Cannot decode account data. Expected RLPList[2] [hash, body], got: ${other.getClass.getSimpleName}"
              )
          }
          val proof = proofList.items.toVector.map {
            case RLPValue(proofBytes) => ByteString(proofBytes)
            case other =>
              throw new RuntimeException(
                s"Cannot decode proof node. Expected RLPValue, got: ${other.getClass.getSimpleName}"
              )
          }
          AccountRange(
            ByteUtils.bytesToBigInt(requestIdBytes),
            accounts,
            proof
          )
        case rlpList: RLPList =>
          throw new RuntimeException(
            s"Cannot decode AccountRange. Expected RLPList[3] with structure " +
              s"[requestId, accounts, proof], but got RLPList[${rlpList.items.size}]"
          )
        case other =>
          throw new RuntimeException(
            s"Cannot decode AccountRange. Expected RLPList, got: ${other.getClass.getSimpleName}"
          )

  /** GetStorageRanges message (0x02)
    *
    * Request for storage slots from given storage tries.
    *
    * @param requestId
    *   Request ID to match up responses
    * @param rootHash
    *   Root hash of the account trie to serve
    * @param accountHashes
    *   List of account hashes whose storage to retrieve
    * @param startingHash
    *   Storage slot hash to start from
    * @param limitHash
    *   Storage slot hash after which to stop
    * @param responseBytes
    *   Soft limit at which to stop returning data
    */
  case class GetStorageRanges(
      requestId: BigInt,
      rootHash: ByteString,
      accountHashes: Seq[ByteString],
      startingHash: ByteString,
      limitHash: ByteString,
      responseBytes: BigInt
  ) extends Message:
    override def code: Int = Codes.GetStorageRangesCode
    override def toShortString: String =
      s"GetStorageRanges(reqId=$requestId, accounts=${accountHashes.size}, bytes=$responseBytes)"

  object GetStorageRanges:
    implicit class GetStorageRangesEnc(val underlyingMsg: GetStorageRanges)
        extends MessageSerializableImplicit[GetStorageRanges](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetStorageRangesCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        val accountHashesList = accountHashes.map(h => RLPValue(h.toArray[Byte]))
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          RLPValue(rootHash.toArray[Byte]),
          RLPList(accountHashesList*),
          RLPValue(startingHash.toArray[Byte]),
          RLPValue(limitHash.toArray[Byte]),
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(responseBytes))
        )

    extension (bytes: Array[Byte])
      def toGetStorageRanges: GetStorageRanges = rawDecode(bytes) match
        case RLPList(
              RLPValue(requestIdBytes),
              RLPValue(rootHashBytes),
              accountHashesList: RLPList,
              RLPValue(startingHashBytes),
              RLPValue(limitHashBytes),
              RLPValue(responseBytesBytes)
            ) =>
          val accountHashes = accountHashesList.items.toVector.map {
            case RLPValue(hashBytes) => ByteString(hashBytes)
            case other =>
              throw new RuntimeException(
                s"Cannot decode account hash. Expected RLPValue, got: ${other.getClass.getSimpleName}"
              )
          }
          GetStorageRanges(
            ByteUtils.bytesToBigInt(requestIdBytes),
            ByteString(rootHashBytes),
            accountHashes,
            ByteString(startingHashBytes),
            ByteString(limitHashBytes),
            ByteUtils.bytesToBigInt(responseBytesBytes)
          )
        case rlpList: RLPList =>
          throw new RuntimeException(
            s"Cannot decode GetStorageRanges. Expected RLPList[6] with structure " +
              s"[requestId, rootHash, accounts, startingHash, limitHash, responseBytes], " +
              s"but got RLPList[${rlpList.items.size}]"
          )
        case other =>
          throw new RuntimeException(
            s"Cannot decode GetStorageRanges. Expected RLPList, got: ${other.getClass.getSimpleName}"
          )

  /** StorageRanges message (0x03)
    *
    * Response containing storage slots and Merkle proofs.
    *
    * @param requestId
    *   ID of the request this is a response for
    * @param slots
    *   List of storage slot sets (one per account)
    * @param proof
    *   List of trie nodes proving the storage ranges
    */
  case class StorageRanges(
      requestId: BigInt,
      slots: Seq[Seq[(ByteString, ByteString)]], // Per account: (slotHash, slotValue)
      proof: Seq[ByteString]
  ) extends Message:
    override def code: Int = Codes.StorageRangesCode
    override def toShortString: String =
      s"StorageRanges(reqId=$requestId, slotSets=${slots.size}, proofNodes=${proof.size})"

  object StorageRanges:
    implicit class StorageRangesEnc(val underlyingMsg: StorageRanges)
        extends MessageSerializableImplicit[StorageRanges](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.StorageRangesCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        // Encode slots as list of lists of [hash, value] pairs
        val slotsList = slots.map { accountSlots =>
          val slotPairs = accountSlots.map { case (hash, value) =>
            RLPList(
              RLPValue(hash.toArray[Byte]),
              RLPValue(value.toArray[Byte])
            )
          }
          RLPList(slotPairs*)
        }
        // Encode proof as list of byte arrays
        val proofList = proof.map(p => RLPValue(p.toArray[Byte]))

        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          RLPList(slotsList*),
          RLPList(proofList*)
        )

    extension (bytes: Array[Byte])
      def toStorageRanges: StorageRanges = rawDecode(bytes) match
        case RLPList(
              RLPValue(requestIdBytes),
              slotsList: RLPList,
              proofList: RLPList
            ) =>
          val slots = slotsList.items.toVector.map {
            case accountSlots: RLPList =>
              accountSlots.items.toVector.map {
                case RLPList(RLPValue(hashBytes), RLPValue(valueBytes)) =>
                  (ByteString(hashBytes), ByteString(valueBytes))
                case other =>
                  throw new RuntimeException(
                    s"Cannot decode storage slot. Expected RLPList[2] [hash, value], got: ${other.getClass.getSimpleName}"
                  )
              }
            case other =>
              throw new RuntimeException(
                s"Cannot decode storage slots for account. Expected RLPList, got: ${other.getClass.getSimpleName}"
              )
          }
          val proof = proofList.items.toVector.map {
            case RLPValue(proofBytes) => ByteString(proofBytes)
            case other =>
              throw new RuntimeException(
                s"Cannot decode proof node. Expected RLPValue, got: ${other.getClass.getSimpleName}"
              )
          }
          StorageRanges(
            ByteUtils.bytesToBigInt(requestIdBytes),
            slots,
            proof
          )
        case rlpList: RLPList =>
          throw new RuntimeException(
            s"Cannot decode StorageRanges. Expected RLPList[3] with structure " +
              s"[requestId, slots, proof], but got RLPList[${rlpList.items.size}]"
          )
        case other =>
          throw new RuntimeException(
            s"Cannot decode StorageRanges. Expected RLPList, got: ${other.getClass.getSimpleName}"
          )

  /** GetByteCodes message (0x04)
    *
    * Request for contract bytecodes by their code hashes.
    *
    * @param requestId
    *   Request ID to match up responses
    * @param hashes
    *   List of bytecode hashes to retrieve
    * @param responseBytes
    *   Soft limit at which to stop returning data
    */
  case class GetByteCodes(
      requestId: BigInt,
      hashes: Seq[ByteString],
      responseBytes: BigInt
  ) extends Message
      with ETHPackets.HasRequestId:
    override def code: Int = Codes.GetByteCodesCode
    override def toShortString: String =
      s"GetByteCodes(reqId=$requestId, hashes=${hashes.size}, bytes=$responseBytes)"

  object GetByteCodes:
    implicit class GetByteCodesEnc(val underlyingMsg: GetByteCodes)
        extends MessageSerializableImplicit[GetByteCodes](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetByteCodesCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        val hashesList = hashes.map(h => RLPValue(h.toArray[Byte]))
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          RLPList(hashesList*),
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(responseBytes))
        )

    extension (bytes: Array[Byte])
      def toGetByteCodes: GetByteCodes = rawDecode(bytes) match
        case RLPList(
              RLPValue(requestIdBytes),
              hashesList: RLPList,
              RLPValue(responseBytesBytes)
            ) =>
          val hashes = hashesList.items.toVector.map {
            case RLPValue(hashBytes) => ByteString(hashBytes)
            case other =>
              throw new RuntimeException(
                s"Cannot decode bytecode hash. Expected RLPValue, got: ${other.getClass.getSimpleName}"
              )
          }
          GetByteCodes(
            ByteUtils.bytesToBigInt(requestIdBytes),
            hashes,
            ByteUtils.bytesToBigInt(responseBytesBytes)
          )
        case rlpList: RLPList =>
          throw new RuntimeException(
            s"Cannot decode GetByteCodes. Expected RLPList[3] with structure " +
              s"[requestId, hashes, responseBytes], but got RLPList[${rlpList.items.size}]"
          )
        case other =>
          throw new RuntimeException(
            s"Cannot decode GetByteCodes. Expected RLPList, got: ${other.getClass.getSimpleName}"
          )

  /** ByteCodes message (0x05)
    *
    * Response containing requested contract bytecodes.
    *
    * @param requestId
    *   ID of the request this is a response for
    * @param codes
    *   List of contract bytecodes
    */
  case class ByteCodes(
      requestId: BigInt,
      codes: Seq[ByteString]
  ) extends Message
      with ETHPackets.HasRequestId:
    override def code: Int = Codes.ByteCodesCode
    override def toShortString: String =
      s"ByteCodes(reqId=$requestId, codes=${codes.size})"

  object ByteCodes:
    implicit class ByteCodesEnc(val underlyingMsg: ByteCodes)
        extends MessageSerializableImplicit[ByteCodes](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.ByteCodesCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        val codesList = codes.map(c => RLPValue(c.toArray[Byte]))
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          RLPList(codesList*)
        )

    extension (bytes: Array[Byte])
      def toByteCodes: ByteCodes = rawDecode(bytes) match
        case RLPList(
              RLPValue(requestIdBytes),
              codesList: RLPList
            ) =>
          val codes = codesList.items.toVector.map {
            case RLPValue(codeBytes) => ByteString(codeBytes)
            case other =>
              throw new RuntimeException(
                s"Cannot decode bytecode. Expected RLPValue, got: ${other.getClass.getSimpleName}"
              )
          }
          ByteCodes(
            ByteUtils.bytesToBigInt(requestIdBytes),
            codes
          )
        case rlpList: RLPList =>
          throw new RuntimeException(
            s"Cannot decode ByteCodes. Expected RLPList[2] with structure " +
              s"[requestId, codes], but got RLPList[${rlpList.items.size}]"
          )
        case other =>
          throw new RuntimeException(
            s"Cannot decode ByteCodes. Expected RLPList, got: ${other.getClass.getSimpleName}"
          )

  /** GetTrieNodes message (0x06)
    *
    * Request for trie nodes by their path and hash.
    *
    * @param requestId
    *   Request ID to match up responses
    * @param rootHash
    *   Root hash of the trie to serve nodes from
    * @param paths
    *   List of trie paths to retrieve (each path is a list of node hashes)
    * @param responseBytes
    *   Soft limit at which to stop returning data
    */
  case class GetTrieNodes(
      requestId: BigInt,
      rootHash: ByteString,
      paths: Seq[Seq[ByteString]], // List of paths (each path is a list of node hashes)
      responseBytes: BigInt
  ) extends Message
      with ETHPackets.HasRequestId:
    override def code: Int = Codes.GetTrieNodesCode
    override def toShortString: String =
      s"GetTrieNodes(reqId=$requestId, paths=${paths.size}, bytes=$responseBytes)"

  object GetTrieNodes:
    implicit class GetTrieNodesEnc(val underlyingMsg: GetTrieNodes)
        extends MessageSerializableImplicit[GetTrieNodes](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetTrieNodesCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        // Encode paths as list of lists of node hashes
        val pathsList = paths.map { path =>
          val nodeHashes = path.map(h => RLPValue(h.toArray[Byte]))
          RLPList(nodeHashes*)
        }
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          RLPValue(rootHash.toArray[Byte]),
          RLPList(pathsList*),
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(responseBytes))
        )

    extension (bytes: Array[Byte])
      def toGetTrieNodes: GetTrieNodes = rawDecode(bytes) match
        case RLPList(
              RLPValue(requestIdBytes),
              RLPValue(rootHashBytes),
              pathsList: RLPList,
              RLPValue(responseBytesBytes)
            ) =>
          val paths = pathsList.items.toVector.map {
            case path: RLPList =>
              path.items.toVector.map {
                case RLPValue(hashBytes) => ByteString(hashBytes)
                case other =>
                  throw new RuntimeException(
                    s"Cannot decode node hash in path. Expected RLPValue, got: ${other.getClass.getSimpleName}"
                  )
              }
            case other =>
              throw new RuntimeException(
                s"Cannot decode path. Expected RLPList, got: ${other.getClass.getSimpleName}"
              )
          }
          GetTrieNodes(
            ByteUtils.bytesToBigInt(requestIdBytes),
            ByteString(rootHashBytes),
            paths,
            ByteUtils.bytesToBigInt(responseBytesBytes)
          )
        case rlpList: RLPList =>
          throw new RuntimeException(
            s"Cannot decode GetTrieNodes. Expected RLPList[4] with structure " +
              s"[requestId, rootHash, paths, responseBytes], but got RLPList[${rlpList.items.size}]"
          )
        case other =>
          throw new RuntimeException(
            s"Cannot decode GetTrieNodes. Expected RLPList, got: ${other.getClass.getSimpleName}"
          )

  /** TrieNodes message (0x07)
    *
    * Response containing requested trie nodes.
    *
    * @param requestId
    *   ID of the request this is a response for
    * @param nodes
    *   List of trie nodes (RLP-encoded)
    */
  case class TrieNodes(
      requestId: BigInt,
      nodes: Seq[ByteString]
  ) extends Message
      with ETHPackets.HasRequestId:
    override def code: Int = Codes.TrieNodesCode
    override def toShortString: String =
      s"TrieNodes(reqId=$requestId, nodes=${nodes.size})"

  object TrieNodes:
    implicit class TrieNodesEnc(val underlyingMsg: TrieNodes)
        extends MessageSerializableImplicit[TrieNodes](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.TrieNodesCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        val nodesList = nodes.map(n => RLPValue(n.toArray[Byte]))
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          RLPList(nodesList*)
        )

    extension (bytes: Array[Byte])
      def toTrieNodes: TrieNodes = rawDecode(bytes) match
        case RLPList(
              RLPValue(requestIdBytes),
              nodesList: RLPList
            ) =>
          val nodes = nodesList.items.toVector.map {
            case RLPValue(nodeBytes) => ByteString(nodeBytes)
            case other =>
              throw new RuntimeException(
                s"Cannot decode trie node. Expected RLPValue, got: ${other.getClass.getSimpleName}"
              )
          }
          TrieNodes(
            ByteUtils.bytesToBigInt(requestIdBytes),
            nodes
          )
        case rlpList: RLPList =>
          throw new RuntimeException(
            s"Cannot decode TrieNodes. Expected RLPList[2] with structure " +
              s"[requestId, nodes], but got RLPList[${rlpList.items.size}]"
          )
        case other =>
          throw new RuntimeException(
            s"Cannot decode TrieNodes. Expected RLPList, got: ${other.getClass.getSimpleName}"
          )

  /** GetAccessLists message (0x08, snap/2 only — EIP-8189)
    *
    * Request for block access lists (EIP-7928) by block hash. Distinct from ETH/71's `GetBlockAccessLists` — same
    * positional-response semantics (one entry per requested hash, RLP empty string for an unavailable BAL), served over
    * the SNAP satellite protocol instead of the ETH base protocol so a snap-sync client can catch up state without also
    * negotiating eth/71.
    *
    * @param requestId
    *   Request ID to match up responses
    * @param hashes
    *   Block hashes to retrieve BALs for
    * @param responseBytes
    *   Soft limit at which to stop returning data
    */
  case class GetAccessLists(
      requestId: BigInt,
      hashes: Seq[ByteString],
      responseBytes: BigInt
  ) extends Message:
    override def code: Int = Codes.GetAccessListsCode
    override def toShortString: String =
      s"GetAccessLists(reqId=$requestId, hashes=${hashes.size}, bytes=$responseBytes)"

  object GetAccessLists:
    implicit class GetAccessListsEnc(val underlyingMsg: GetAccessLists)
        extends MessageSerializableImplicit[GetAccessLists](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.GetAccessListsCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          RLPList(hashes.map(h => RLPValue(h.toArray[Byte]))*),
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(responseBytes))
        )

    extension (bytes: Array[Byte])
      def toGetAccessLists: GetAccessLists = rawDecode(bytes) match
        case RLPList(
              RLPValue(requestIdBytes),
              hashesList: RLPList,
              RLPValue(responseBytesBytes)
            ) =>
          val hashes = hashesList.items.toVector.map {
            case RLPValue(hashBytes) => ByteString(hashBytes)
            case other =>
              throw new RuntimeException(
                s"Cannot decode block hash. Expected RLPValue, got: ${other.getClass.getSimpleName}"
              )
          }
          GetAccessLists(
            ByteUtils.bytesToBigInt(requestIdBytes),
            hashes,
            ByteUtils.bytesToBigInt(responseBytesBytes)
          )
        case rlpList: RLPList =>
          throw new RuntimeException(
            s"Cannot decode GetAccessLists. Expected RLPList[3] with structure " +
              s"[requestId, hashes, responseBytes], but got RLPList[${rlpList.items.size}]"
          )
        case other =>
          throw new RuntimeException(
            s"Cannot decode GetAccessLists. Expected RLPList, got: ${other.getClass.getSimpleName}"
          )

  /** AccessLists message (0x09, snap/2 only — EIP-8189)
    *
    * Response to `GetAccessLists`. One entry per requested hash, in request order. Per EIP-8189/EIP-8159, an
    * unavailable BAL is signalled by the RLP *empty string* (`0x80`) at that position — never by omitting the position,
    * since an empty list `[]` is itself a valid (empty) access list and must stay distinguishable. Entries are kept as
    * raw `RLPEncodeable` (opaque passthrough, same pattern as `Receipts68.receiptsForBlocks`) because fukuii does not
    * decode BAL internals — it only ever originates or forwards the empty-string sentinel today.
    *
    * @param requestId
    *   ID of the request this is a response for
    * @param accessLists
    *   One raw entry per requested hash
    */
  case class AccessLists(
      requestId: BigInt,
      accessLists: Seq[RLPEncodeable]
  ) extends Message:
    override def code: Int = Codes.AccessListsCode
    override def toShortString: String = s"AccessLists(reqId=$requestId, entries=${accessLists.size})"

  object AccessLists:
    implicit class AccessListsEnc(val underlyingMsg: AccessLists)
        extends MessageSerializableImplicit[AccessLists](underlyingMsg)
        with RLPSerializable:
      override def code: Int = Codes.AccessListsCode
      override def toRLPEncodable: RLPEncodeable =
        import msg.*
        RLPList(
          RLPValue(ByteUtils.bigIntToUnsignedByteArray(requestId)),
          RLPList(accessLists*)
        )

    extension (bytes: Array[Byte])
      def toAccessLists: AccessLists = rawDecode(bytes) match
        case RLPList(
              RLPValue(requestIdBytes),
              accessListsList: RLPList
            ) =>
          AccessLists(
            ByteUtils.bytesToBigInt(requestIdBytes),
            accessListsList.items.toVector
          )
        case rlpList: RLPList =>
          throw new RuntimeException(
            s"Cannot decode AccessLists. Expected RLPList[2] with structure " +
              s"[requestId, accessLists], but got RLPList[${rlpList.items.size}]"
          )
        case other =>
          throw new RuntimeException(
            s"Cannot decode AccessLists. Expected RLPList, got: ${other.getClass.getSimpleName}"
          )
