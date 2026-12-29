package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.engine.PayloadStatus.*
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.BlockExecution
import com.chipprbots.ethereum.ledger.BlockQueue
import com.chipprbots.ethereum.ledger.BlockValidation
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.SignedTransactionEnc
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.*
import com.chipprbots.ethereum.testing.Tags.*

/** engine_newPayload: a transaction in a non-canonical encoding is a transaction that does not decode, so the payload
  * is INVALID with latestValidHash null, as go-ethereum's ExecutableDataToBlock answers for `tx.UnmarshalBinary`'s rlp
  * errors (ErrCanonInt, ErrCanonSize, ErrMoreThanOneValue).
  */
class EngineApiNonCanonicalTransactionSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val zero32 = ByteString(new Array[Byte](32))
  private val Sig = ECDSASignature(BigInt(1), BigInt(2), BigInt(27))
  private val Recipient = Some(Address(ByteString(Array.fill[Byte](20)(0x33.toByte))))

  private val legacy: Array[Byte] =
    SignedTransaction(LegacyTransaction(5, GasPrice(3), GasAmount(50000), Recipient, 7, ByteString.empty), Sig).toBytes
  private val type2: Array[Byte] = SignedTransaction(
    TransactionWithDynamicFee(1, 5, 1, 2, GasAmount(50000), Recipient, 7, ByteString.empty, Nil),
    Sig
  ).toBytes

  /** `canonical` with payload item `index` replaced. */
  private def edit(canonical: Array[Byte], index: Int, item: RLPEncodeable): ByteString =
    val typed = (canonical.head & 0xff) < 0x80
    val body = rawDecode(if typed then canonical.tail else canonical).asInstanceOf[RLPList]
    val encoded = rlp.encode(RLPList(body.items.updated(index, item)*))
    ByteString(if typed then canonical.head +: encoded else encoded)

  /** The type-2 transaction with its chainId (01) written as the one-byte string 81 01. */
  private val chainIdLong: ByteString =
    val body = rawDecode(type2.tail).asInstanceOf[RLPList]
    val payload = Array(0x81.toByte, 0x01.toByte) ++ body.items.tail.flatMap(i => rlp.encode(i).toSeq)
    ByteString(type2.head +: ((0xc0 + payload.length).toByte +: payload))

  /** (label, the non-canonical transaction, the text its error carries) */
  private val failures: List[(String, ByteString, String)] = List(
    ("type 2 nonce 00 05", edit(type2, 1, RLPValue(Array(0.toByte, 5.toByte))), "non-canonical integer"),
    ("type 2 value 00", edit(type2, 6, RLPValue(Array(0.toByte))), "non-canonical integer"),
    ("type 2 gas limit of 9 bytes", edit(type2, 4, RLPValue(1.toByte +: Array.fill[Byte](8)(0))), "9 bytes"),
    ("type 2 chainId 81 01", chainIdLong, "non-canonical size"),
    ("type 2 with a byte after it", ByteString(type2 :+ 0.toByte), "more than one value"),
    (
      "legacy gas limit 00 c3 50",
      edit(legacy, 2, RLPValue(Array(0.toByte, 0xc3.toByte, 0x50.toByte))),
      "non-canonical"
    ),
    ("legacy with a byte after it", ByteString(legacy :+ 0.toByte), "more than one value")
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

    "answer INVALID, latestValidHash null, for a transaction in a non-canonical encoding, in every payload shape" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      for
        (shape, withFields) <- shapes
        (label, bad, text) <- failures
      do
        withClue(s"$shape, $label: ") {
          val status =
            engineApi.newPayload(withFields(payload(Seq(ByteString(legacy), bad)))).unsafeRunSync()
          status.status shouldBe Invalid
          status.latestValidHash shouldBe None
          status.validationError.get should startWith("invalid transaction 1: ")
          status.validationError.get should include(text)
          engineApi.invalidBlocksSnapshot shouldBe empty
          blockchainReader.getBlockHeaderByNumber(1) shouldBe None
        }

    "decode the canonical encodings, and go on to the payload's other checks" taggedAs (
      UnitTest,
      ConsensusTest
    ) in new Setup:
      for (shape, withFields) <- shapes do
        withClue(s"$shape: ") {
          val status =
            engineApi.newPayload(withFields(payload(Seq(ByteString(legacy), ByteString(type2))))).unsafeRunSync()
          (status.validationError.getOrElse("") should not).startWith("invalid transaction")
        }
  }
