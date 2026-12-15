package com.chipprbots.ethereum.transactions

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.security.SecureRandomBuilder
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** A blob transaction travels only in a PooledTransactions reply, with its sidecar. In a Transactions (0x02) message it
  * is a protocol violation: go-ethereum drops the message and the peer (eth/handler_eth.go handleTransactions,
  * "disallowed broadcast blob transaction"). A bare type-3 decodes and is refused by [[SignedTransactionsFilterActor]];
  * a network-wrapped one does not decode as a Transactions item at all, and an undecodable message drops the peer
  * (RLPxConnectionHandler DECODE_ERROR).
  */
// scalastyle:off magic.number
class BlobTransactionBroadcastSpec
    extends ScalaTestWithActorTestKit(ConfigFactory.load())
    with AnyFlatSpecLike
    with Matchers
    with SecureRandomBuilder:

  private val keyPair = crypto.generateKeyPair(secureRandom)

  private def legacy(): SignedTransaction =
    SignedTransaction.sign(
      LegacyTransaction(0, GasPrice(1), GasAmount(21000), Some(Address(42)), 10, ByteString.empty),
      keyPair,
      Some(0x3d)
    )

  private def blob(): SignedTransaction =
    SignedTransaction.sign(
      BlobTransaction(
        chainId = 0x3d,
        nonce = 0,
        maxPriorityFeePerGas = 1,
        maxFeePerGas = 1000,
        gasLimit = GasAmount(21000),
        receivingAddress = Some(Address(42)),
        value = 0,
        payload = ByteString.empty,
        accessList = Nil,
        maxFeePerBlobGas = 1,
        blobVersionedHashes = List(BlobVersionedHash(ByteString(0x01.toByte +: Array.fill[Byte](31)(0))))
      ),
      keyPair,
      Some(0x3d)
    )

  /** An EIP-8141 frame transaction (type 6), carrying blobs when `hashes` is non-empty. */
  private def frame(hashes: List[BlobVersionedHash]): SignedTransaction =
    SignedTransaction(
      FrameTransaction(
        chainId = 0x3d,
        nonceKeys = Vector.empty,
        nonce = 0,
        sender = Address(43),
        frames = Vector(Frame(Frame.ModeSender, 0, None, 50000, 0, 0, ByteString.empty)),
        maxFee = BigInt(10).pow(15),
        maxPriorityFeePerGas = 1,
        blobVersionedHashes = hashes
      )
    )

  private val oneHash = List(BlobVersionedHash(ByteString(0x01.toByte +: Array.fill[Byte](31)(0))))

  private def spawnFilter(accept: Boolean) =
    val ptm = createTestProbe[PendingTransactionsManager.Command]()
    val bus = createTestProbe[PeerEventBusActor.Command]()
    val dropped = createTestProbe[PeerId]()
    val filter = spawn(
      SignedTransactionsFilterActor(ptm.ref, bus.ref, () => Timestamp.Zero, peer => dropped.ref ! peer, () => accept)
    )
    (ptm, dropped, filter)

  "SignedTransactionsFilterActor" should "drop a Transactions message carrying a blob tx, and the peer" taggedAs (
    UnitTest
  ) in {
    val (ptm, dropped, filter) = spawnFilter(accept = true)
    filter ! SignedTransactionsFilterActor.PeerSignedTransactions(
      SignedTransactions(Seq(legacy(), blob())),
      PeerId("p1")
    )
    dropped.expectMessage(5.seconds, PeerId("p1"))
    // nothing of the message is taken, the legacy tx included
    ptm.expectNoMessage(500.millis)
  }

  it should "drop the peer however many txs the message carries (the chunked recovery path)" taggedAs UnitTest in {
    val (ptm, dropped, filter) = spawnFilter(accept = true)
    val many = Seq.fill(300)(legacy()) :+ blob()
    filter ! SignedTransactionsFilterActor.PeerSignedTransactions(SignedTransactions(many), PeerId("p2"))
    dropped.expectMessage(5.seconds, PeerId("p2"))
    ptm.expectNoMessage(500.millis)
  }

  it should "pass a Transactions message without a blob tx on, and keep the peer (control)" taggedAs UnitTest in {
    val (ptm, dropped, filter) = spawnFilter(accept = true)
    val stx = legacy()
    filter ! SignedTransactionsFilterActor.PeerSignedTransactions(SignedTransactions(Seq(stx)), PeerId("p1"))
    ptm
      .expectMessageType[PendingTransactionsManager.ProperSignedTransactions](5.seconds)
      .signedTransactions
      .map(
        _.tx
      ) shouldBe Set(stx)
    dropped.expectNoMessage(300.millis)
  }

  it should "ignore the message, and keep the peer, while the node takes no peer txs" taggedAs UnitTest in {
    val (ptm, dropped, filter) = spawnFilter(accept = false)
    filter ! SignedTransactionsFilterActor.PeerSignedTransactions(SignedTransactions(Seq(blob())), PeerId("p1"))
    dropped.expectNoMessage(300.millis)
    ptm.expectNoMessage(200.millis)
  }

  it should "drop the message and the peer on Mordor too, where no blob tx is valid" taggedAs UnitTest in {
    val mordor = com.chipprbots.ethereum.utils.BlockchainConfig.fromRawConfig(
      ConfigFactory.load().getConfig("fukuii.blockchains.mordor")
    )
    mordor.chainId.value shouldBe BigInt(63)
    val ptm = createTestProbe[PendingTransactionsManager.Command]()
    val bus = createTestProbe[PeerEventBusActor.Command]()
    val dropped = createTestProbe[PeerId]()
    val filter = spawn(
      SignedTransactionsFilterActor(
        ptm.ref,
        bus.ref,
        () => Timestamp.Zero,
        peer => dropped.ref ! peer,
        () => true,
        mordor
      )
    )
    val mordorBlob =
      SignedTransaction.sign(blob().tx.asInstanceOf[BlobTransaction].copy(chainId = 63), keyPair, Some(63))
    filter ! SignedTransactionsFilterActor.PeerSignedTransactions(SignedTransactions(Seq(mordorBlob)), PeerId("p3"))
    dropped.expectMessage(5.seconds, PeerId("p3"))
    ptm.expectNoMessage(500.millis)
  }

  // EIP-8141 "Networking": a frame tx with blob versioned hashes is not broadcast in Transactions either (B-752).

  it should "drop a Transactions message carrying a blob-carrying frame tx, and the peer" taggedAs UnitTest in {
    val (ptm, dropped, filter) = spawnFilter(accept = true)
    filter ! SignedTransactionsFilterActor.PeerSignedTransactions(
      SignedTransactions(Seq(legacy(), frame(oneHash))),
      PeerId("p4")
    )
    dropped.expectMessage(5.seconds, PeerId("p4"))
    ptm.expectNoMessage(500.millis)
  }

  it should "keep the peer that sends a frame tx with no blob versioned hashes" taggedAs UnitTest in {
    val (_, dropped, filter) = spawnFilter(accept = true)
    filter ! SignedTransactionsFilterActor.PeerSignedTransactions(
      SignedTransactions(Seq(frame(Nil))),
      PeerId("p5")
    )
    // whether the pool takes it is T088's; the peer is not at fault
    dropped.expectNoMessage(500.millis)
  }

  it should "treat every type-3 tx, and only a blob-carrying type 6, as blob-carrying" taggedAs UnitTest in {
    SignedTransactionsFilterActor.carriesBlobs(blob().tx) shouldBe true
    SignedTransactionsFilterActor.carriesBlobs(
      blob().tx.asInstanceOf[BlobTransaction].copy(blobVersionedHashes = Nil)
    ) shouldBe
      true
    SignedTransactionsFilterActor.carriesBlobs(frame(oneHash).tx) shouldBe true
    SignedTransactionsFilterActor.carriesBlobs(frame(Nil).tx) shouldBe false
    SignedTransactionsFilterActor.carriesBlobs(legacy().tx) shouldBe false
  }

  "A Transactions message" should "decode a bare blob tx as a blob tx" taggedAs UnitTest in {
    val stx = blob()
    val bytes = SignedTransactionsEnc(SignedTransactions(Seq(stx))).toBytes
    bytes.toSignedTransactions.txs.map(_.tx) shouldBe Seq(stx.tx)
  }

  it should "not decode with a network-wrapped blob tx in it" taggedAs UnitTest in {
    val stx = blob()
    val body = SignedTransactionEnc(stx).toRLPEncodable match
      case p: rlp.PrefixedRLPEncodable => p.prefixedRLPEncodeable
      case other                       => fail(s"not a typed encoding: $other")
    val empty = rlp.RLPList()
    val wrapped = rlp.RLPValue(0x03.toByte +: rlp.encode(rlp.RLPList(body, empty, empty, empty)))
    val message = rlp.encode(rlp.RLPList(wrapped))
    an[Exception] should be thrownBy message.toSignedTransactions
  }

  it should "not decode with a network-wrapped blob-carrying frame tx in it" taggedAs UnitTest in {
    val stx = frame(oneHash)
    val body = FrameTransaction.payload(stx.tx.asInstanceOf[FrameTransaction])
    val empty = rlp.RLPList()
    val wrapped =
      rlp.RLPValue(
        FrameTransaction.Type +: rlp.encode(rlp.RLPList(body, rlp.RLPValue(Array[Byte](1)), empty, empty, empty))
      )
    val message = rlp.encode(rlp.RLPList(wrapped))
    an[Exception] should be thrownBy message.toSignedTransactions
  }
