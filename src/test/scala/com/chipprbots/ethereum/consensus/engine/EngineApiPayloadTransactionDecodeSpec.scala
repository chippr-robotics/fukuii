package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.json4s.JsonAST.JArray
import org.json4s.JsonAST.JInt
import org.json4s.JsonAST.JNull
import org.json4s.JsonAST.JObject
import org.json4s.JsonAST.JString
import org.json4s.JsonAST.JValue
import org.json4s.jvalue2monadic
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.engine.PayloadStatus.*
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockQueue
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.SignedTransactionEnc
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.testing.Tags.*

/** engine_newPayload: a payload with a transaction that does not decode is INVALID with latestValidHash null, as
  * go-ethereum's ExecutableDataToBlock ("invalid transaction %d: %v") answered through api.invalid(err, nil). Every
  * newPayload version reaches the same decode, so each payload shape (V1 to V5) is run through it, and one request goes
  * through the controller to pin the wire answer.
  */
class EngineApiPayloadTransactionDecodeSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val zero32 = ByteString(new Array[Byte](32))
  private val Sig = ECDSASignature(BigInt(1), BigInt(2), BigInt(27))
  private val Target = Address(ByteString(Array.fill[Byte](20)(0x22.toByte)))
  private val Recipient = Some(Address(ByteString(Array.fill[Byte](20)(0x33.toByte))))
  private val Slot32: Array[Byte] = Array.fill[Byte](31)(0) :+ 0x2a.toByte
  private val Al = List(AccessListItem(Target, List(StorageKey(BigInt(0x2a)))))

  private val type1 = SignedTransaction(
    TransactionWithAccessList(1, 0, GasPrice(1), GasAmount(50000), Recipient, 0, ByteString.empty, Al),
    Sig
  ).toBytes
  private val type2 = SignedTransaction(
    TransactionWithDynamicFee(1, 0, 1, 2, GasAmount(50000), Recipient, 0, ByteString.empty, Al),
    Sig
  ).toBytes
  private val type3 = SignedTransaction(
    BlobTransaction(
      1,
      0,
      1,
      2,
      GasAmount(50000),
      Recipient,
      0,
      ByteString.empty,
      Al,
      1,
      List(BlobVersionedHash(ByteString(0x01.toByte +: Array.fill[Byte](31)(0))))
    ),
    Sig
  ).toBytes

  private val Delegate = Array.fill[Byte](20)(0x22.toByte)
  private val type4 = SignedTransaction(
    SetCodeTransaction(
      1,
      0,
      1,
      2,
      GasAmount(50000),
      Recipient,
      0,
      ByteString.empty,
      Nil,
      List(SetCodeAuthorization(1, Address(ByteString(Delegate)), 0, 1, 1, 1))
    ),
    Sig
  ).toBytes

  /** An EIP-7702 authorization tuple, [chainId, address, nonce, yParity, r, s], with one slot replaced. */
  private def auth(slot: Int, item: RLPEncodeable): RLPList =
    val one = RLPValue(Array(1.toByte))
    val canonical = Vector[RLPEncodeable](one, RLPValue(Delegate), RLPValue(Array.emptyByteArray), one, one, one)
    RLPList(canonical.updated(slot, item)*)

  /** 1 followed by n zero bytes: the first value that needs n + 1 bytes. */
  private def wide(n: Int): RLPValue = RLPValue(1.toByte +: Array.fill[Byte](n)(0))

  /** The typed transaction `canonical` with body item `index` replaced. */
  private def edit(canonical: Array[Byte], index: Int, item: RLPEncodeable): ByteString =
    val body = rawDecode(canonical.tail).asInstanceOf[RLPList]
    ByteString(canonical.head +: rlp.encode(RLPList(body.items.updated(index, item)*)))

  private val to20 = Recipient.get.bytes.toArray

  /** (label, the undecodable transaction, the text its error carries) */
  private val failures: List[(String, ByteString, String)] = List(
    (
      "33-byte storage key",
      edit(type1, 7, RLPList(RLPList(RLPValue(Target.bytes.toArray), RLPList(RLPValue(1.toByte +: Slot32))))),
      "access list storage key"
    ),
    (
      "21-byte access-list address",
      edit(type1, 7, RLPList(RLPList(RLPValue(0.toByte +: Target.bytes.toArray), RLPList(RLPValue(Slot32))))),
      "access list address"
    ),
    ("empty access-list tuple", edit(type1, 7, RLPList(RLPList())), "access list tuple"),
    ("21-byte to on type 2", edit(type2, 5, RLPValue(0.toByte +: to20)), "transaction to"),
    ("empty to on type 3", edit(type3, 5, RLPValue(Array.emptyByteArray)), "transaction to"),
    (
      "33-byte blob versioned hash",
      edit(type3, 10, RLPList(RLPValue(1.toByte +: Array.fill[Byte](32)(0)))),
      "blob versioned hash"
    ),
    (
      "31-byte blob versioned hash",
      edit(type3, 10, RLPList(RLPValue(1.toByte +: Array.fill[Byte](30)(0)))),
      "blob versioned hash"
    ),
    ("empty blob versioned hash", edit(type3, 10, RLPList(RLPValue(Array.emptyByteArray))), "blob versioned hash"),
    (
      "19-byte authorization address",
      edit(type4, 9, RLPList(auth(1, RLPValue(Delegate.tail)))),
      "authorization address"
    ),
    ("9-byte authorization nonce", edit(type4, 9, RLPList(auth(2, wide(8)))), "authorization nonce"),
    ("2-byte authorization yParity", edit(type4, 9, RLPList(auth(3, wide(1)))), "authorization yParity"),
    ("33-byte authorization chainId", edit(type4, 9, RLPList(auth(0, wide(32)))), "authorization chainId"),
    ("33-byte authorization r", edit(type4, 9, RLPList(auth(4, wide(32)))), "authorization r"),
    ("33-byte authorization s", edit(type4, 9, RLPList(auth(5, wide(32)))), "authorization s"),
    (
      "leading-zero authorization nonce",
      edit(type4, 9, RLPList(auth(2, RLPValue(Array(0.toByte, 1.toByte))))),
      "authorization nonce"
    ),
    (
      "7-item authorization tuple",
      edit(type4, 9, RLPList(RLPList((auth(0, RLPValue(Array(1.toByte))).items :+ RLPValue(Array(1.toByte)))*))),
      "authorization tuple"
    ),
    ("empty bytes", ByteString.empty, ""),
    ("not a transaction", ByteString(0x01.toByte, 0x80.toByte), "")
  )

  private trait Setup extends EphemBlockchainTestSetup:
    override lazy val blockQueue: BlockQueue = BlockQueue(blockchainReader, syncConfig)
    override lazy val blockValidation = new BlockValidation(mining, blockchainReader, blockQueue)
    lazy val blockExec = new BlockExecution(
      blockchain,
      blockchainReader,
      blockchainWriter,
      storagesInstance.storages.evmCodeStorage,
      mining.blockPreparator,
      blockValidation
    )
    lazy val forkChoiceManager = new ForkChoiceManager(blockchainReader, blockchainWriter)
    implicit lazy val typedScheduler: org.apache.pekko.actor.typed.Scheduler = classicSystem.toTyped.scheduler
    lazy val engineApi = new EngineApiService(
      blockchainReader,
      blockchainWriter,
      blockExec,
      forkChoiceManager,
      None,
      stateHeldInPlace = stateHeldAt
    )(using
      blockchainConfig,
      typedScheduler
    )

  private def payload(transactions: Seq[ByteString]): ExecutionPayload =
    ExecutionPayload(
      parentHash = ByteString(Array.fill[Byte](32)(0x11.toByte)),
      feeRecipient = Address(0),
      stateRoot = zero32,
      receiptsRoot = zero32,
      logsBloom = ByteString(new Array[Byte](256)),
      prevRandao = zero32,
      blockNumber = 1,
      gasLimit = 30_000_000,
      gasUsed = 0,
      timestamp = 1,
      extraData = ByteString.empty,
      baseFeePerGas = 7,
      blockHash = ByteString(Array.fill[Byte](32)(0x77.toByte)),
      transactions = transactions
    )

  /** The optional fields each newPayload version adds. */
  private val shapes: List[(String, ExecutionPayload => ExecutionPayload)] = List(
    "V1" -> identity,
    "V2" -> (_.copy(withdrawals = Some(Nil))),
    "V3" -> (_.copy(
      withdrawals = Some(Nil),
      blobGasUsed = Some(0),
      excessBlobGas = Some(0),
      parentBeaconBlockRoot = Some(zero32),
      expectedBlobVersionedHashes = Some(Nil)
    )),
    "V4" -> (_.copy(
      withdrawals = Some(Nil),
      blobGasUsed = Some(0),
      excessBlobGas = Some(0),
      parentBeaconBlockRoot = Some(zero32),
      expectedBlobVersionedHashes = Some(Nil),
      executionRequests = Some(Nil)
    )),
    "V5" -> (_.copy(
      withdrawals = Some(Nil),
      blobGasUsed = Some(0),
      excessBlobGas = Some(0),
      parentBeaconBlockRoot = Some(zero32),
      expectedBlobVersionedHashes = Some(Nil),
      executionRequests = Some(Nil),
      blockAccessList = Some(ByteString(0xc0.toByte)),
      slotNumber = Some(1)
    ))
  )

  "newPayload" should {

    "answer INVALID, latestValidHash null, for every transaction that does not decode, in every payload shape" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      for
        (shape, withFields) <- shapes
        (label, bad, text) <- failures
      do
        withClue(s"$shape, $label: ") {
          // the bad transaction second, after one that decodes, so the index is checked too
          val status = engineApi.newPayload(withFields(payload(Seq(ByteString(type1), bad)))).unsafeRunSync()
          status.status shouldBe Invalid
          status.latestValidHash shouldBe None
          status.validationError.get should startWith("invalid transaction 1: ")
          status.validationError.get should include(text)
          // an envelope verdict: nothing is stored and nothing is recorded as invalid
          engineApi.invalidBlocksSnapshot shouldBe empty
          blockchainReader.getBlockHeaderByHash(BlockHash(withFields(payload(Nil)).blockHash)) shouldBe None
          blockchainReader.getBlockHeaderByNumber(1) shouldBe None
          blockchainReader.getBestBlockNumber shouldBe 0
        }

    "decode a payload whose transactions are canonical, and go on to its other checks" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      for (shape, withFields) <- shapes do
        withClue(s"$shape: ") {
          val status =
            engineApi
              .newPayload(withFields(payload(Seq(ByteString(type1), ByteString(type2), ByteString(type4)))))
              .unsafeRunSync()
          // past the decode: the made-up block hash is what fails
          (status.validationError.getOrElse("") should not).startWith("invalid transaction")
        }
  }

  /** `type3` in the EIP-4844 network form: `0x03 || rlp([tx_payload_body, blobs, commitments, proofs])`. */
  private val type3Eip4844Form: ByteString =
    val body = rawDecode(type3.tail)
    val one = RLPList(RLPValue(Array.fill[Byte](48)(0x0c.toByte)))
    ByteString(0x03.toByte +: rlp.encode(RLPList(body, RLPList(RLPValue(Array.fill[Byte](64)(0))), one, one)))

  /** `type3` in the EIP-7594 network form: `0x03 || rlp([tx_payload_body, 0x01, blobs, commitments, cell_proofs])`. */
  private val type3Eip7594Form: ByteString =
    val body = rawDecode(type3.tail)
    val commitment = RLPList(RLPValue(Array.fill[Byte](48)(0x0c.toByte)))
    val cellProofs = RLPList(Seq.fill(128)(RLPValue(Array.fill[Byte](48)(0x0d.toByte)))*)
    ByteString(
      0x03.toByte +: rlp.encode(
        RLPList(body, RLPValue(Array(1.toByte)), RLPList(RLPValue(Array.fill[Byte](64)(0))), commitment, cellProofs)
      )
    )

  /** The root of the transactions trie over exactly `items`, each its own bytes. */
  private def transactionsRoot(items: Seq[ByteString]): ByteString =
    import com.chipprbots.ethereum.consensus.validators.std.MptListValidator.intByteArraySerializable
    val identity = new com.chipprbots.ethereum.mpt.ByteArraySerializable[Array[Byte]]:
      override def fromBytes(bytes: Array[Byte]): Array[Byte] = bytes
      override def toBytes(input: Array[Byte]): Array[Byte] = input
    val storage = new com.chipprbots.ethereum.db.storage.SerializingMptStorage(
      new com.chipprbots.ethereum.db.storage.ArchiveNodeStorage(
        new com.chipprbots.ethereum.db.storage.NodeStorage(com.chipprbots.ethereum.db.dataSource.EphemDataSource())
      )
    )
    val empty = com.chipprbots.ethereum.mpt.MerklePatriciaTrie[Int, Array[Byte]](storage)(using
      intByteArraySerializable,
      identity
    )
    ByteString(items.zipWithIndex.foldLeft(empty)((t, item) => t.put(item._2, item._1.toArray)).getRootHash)

  /** A V3 payload (Cancun shape) carrying `transactions`, its block hash that of the header newPayload builds, with the
    * transactions root over `rootOver` instead of the payload's own transactions when they differ.
    */
  private def v3Payload(transactions: Seq[ByteString], rootOver: Seq[ByteString]): ExecutionPayload =
    import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostCancun
    val blobGas = BigInt(131072)
    val p = payload(transactions).copy(
      withdrawals = Some(Nil),
      blobGasUsed = Some(blobGas),
      excessBlobGas = Some(0),
      parentBeaconBlockRoot = Some(zero32),
      expectedBlobVersionedHashes = Some(List(ByteString(0x01.toByte +: Array.fill[Byte](31)(0))))
    )
    val header = BlockHeader(
      parentHash = BlockHash(p.parentHash),
      ommersHash = BlockHash(BlockHeader.EmptyOmmers),
      beneficiary = p.feeRecipient.bytes,
      stateRoot = TrieRoot(p.stateRoot),
      transactionsRoot = TrieRoot(transactionsRoot(rootOver)),
      receiptsRoot = TrieRoot(p.receiptsRoot),
      logsBloom = BloomFilter(p.logsBloom),
      difficulty = Difficulty.Zero,
      number = BlockNumber(p.blockNumber),
      gasLimit = GasAmount(p.gasLimit),
      gasUsed = GasAmount(p.gasUsed),
      unixTimestamp = Timestamp(p.timestamp),
      extraData = p.extraData,
      mixHash = BlockHash(p.prevRandao),
      nonce = ByteString(new Array[Byte](8)),
      extraFields = HefPostCancun(p.baseFeePerGas, BlockHeader.EmptyMpt, blobGas, BigInt(0), zero32)
    )
    p.copy(blockHash = header.hash.value)

  "newPayload with a blob transaction in its network form" should {

    val forms = List("EIP-4844 four-element" -> type3Eip4844Form, "EIP-7594 five-element" -> type3Eip7594Form)
    val canonical = ByteString(type3)

    "answer INVALID, latestValidHash null, TYPE_3_TX_WITH_FULL_BLOBS, whichever bytes the block hash commits to" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      for
        (form, wrapped) <- forms
        (root, rootOver) <- List("canonical root" -> Seq(canonical), "root over the wrapped bytes" -> Seq(wrapped))
      do
        withClue(s"$form, $root: ") {
          val status = engineApi.newPayload(v3Payload(Seq(wrapped), rootOver)).unsafeRunSync()
          status.status shouldBe Invalid
          status.latestValidHash shouldBe None
          status.validationError.get should startWith("invalid transaction 0: ")
          status.validationError.get should include("TYPE_3_TX_WITH_FULL_BLOBS")
          // an envelope verdict: nothing is stored and nothing is recorded as invalid
          engineApi.invalidBlocksSnapshot shouldBe empty
          blockchainReader.getBlockHeaderByNumber(1) shouldBe None
          blockchainReader.getBestBlockNumber shouldBe 0
        }

    "decode the same transaction in its canonical form and pass the block-hash check" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      val status: PayloadStatusV1 = engineApi.newPayload(v3Payload(Seq(canonical), Seq(canonical))).unsafeRunSync()
      // past the decode and the hash: the parent is not known, so the payload is not judged
      withClue(s"validationError=${status.validationError}: ") {
        status.status should (be(Accepted).or(be(Syncing)))
        status.validationError shouldBe None
      }
  }

  "engine_newPayloadV1" should {
    "answer the decode failure as an INVALID payload status, not a JSON-RPC error" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      def hex(bs: ByteString): String = "0x" + bs.toArray.map("%02x".format(_)).mkString
      val p: ExecutionPayload = payload(Seq(failures.head._2))
      val json: JObject = JObject(
        List[(String, JValue)](
          "parentHash" -> JString(hex(p.parentHash)),
          "feeRecipient" -> JString(hex(p.feeRecipient.bytes)),
          "stateRoot" -> JString(hex(p.stateRoot)),
          "receiptsRoot" -> JString(hex(p.receiptsRoot)),
          "logsBloom" -> JString(hex(p.logsBloom)),
          "prevRandao" -> JString(hex(p.prevRandao)),
          "blockNumber" -> JString("0x1"),
          "gasLimit" -> JString("0x" + p.gasLimit.toString(16)),
          "gasUsed" -> JString("0x0"),
          "timestamp" -> JString("0x1"),
          "extraData" -> JString("0x"),
          "baseFeePerGas" -> JString("0x7"),
          "blockHash" -> JString(hex(p.blockHash)),
          "transactions" -> JArray(p.transactions.map(t => JString(hex(t))).toList)
        )
      )
      val response: JsonRpcResponse = new EngineApiController(engineApi)
        .handleRequest(JsonRpcRequest("2.0", "engine_newPayloadV1", Some(JArray(List(json))), Some(JInt(1))))
        .unsafeRunSync()
      response.error shouldBe None
      response.result.map(_ \ "status") shouldBe Some(JString("INVALID"))
      response.result.map(_ \ "latestValidHash") shouldBe Some(JNull)
      response.result.map(_ \ "validationError") match
        case Some(JString(msg)) => msg should startWith("invalid transaction 0: ")
        case other              => fail(s"validationError: $other")
  }
