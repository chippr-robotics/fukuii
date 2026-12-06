package com.chipprbots.ethereum.network.p2p.messages

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobVersionedHash
import com.chipprbots.ethereum.domain.Frame
import com.chipprbots.ethereum.domain.FrameNonce
import com.chipprbots.ethereum.domain.FrameTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.PooledTransactions
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.PooledTransactions.*
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.SignedTransactions.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPEncodeable
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.rlp.rawDecode
import com.chipprbots.ethereum.transactions.BlobCells
import com.chipprbots.ethereum.transactions.BlobSidecar

/** EIP-8141 "Networking" (B-741, spec 032 T101): a frame transaction (type 0x06) with non-empty `blob_versioned_hashes`
  * is propagated with its sidecar exactly as a blob transaction. In PooledTransactions its payload is wrapped per
  * EIP-7594, `0x06 || rlp([tx_payload_body, wrapper_version, blobs, commitments, cell_proofs])`, and validated by
  * EIP-7594's rules. A frame transaction with no blob versioned hashes uses the plain payload, with no wrapper.
  *
  * The sidecar parts (one blob, its commitment, 128 cell proofs) are those of the execution-apis EIP-7594 vector
  * `BlobTxSidecarWrapperSpec` uses; the frame transaction names that commitment's versioned hash.
  */
class FrameTxBlobSidecarSpec extends AnyFlatSpec with Matchers:

  private val vectorItems: Seq[RLPEncodeable] =
    val is = getClass.getResourceAsStream("/eip7594-blob-tx-wrapper.rlp")
    val bytes =
      try is.readAllBytes()
      finally is.close()
    rawDecode(bytes.tail) match
      case l: RLPList => l.items
      case other      => fail(s"expected an RLP list wrapper, got $other")

  private val version = vectorItems(1)
  private val blobs = vectorItems(2)
  private val commitments = vectorItems(3)
  private val cellProofs = vectorItems(4)

  private val commitment: Array[Byte] = commitments.asInstanceOf[RLPList].items.head.asInstanceOf[RLPValue].bytes

  /** EIP-4844 `kzg_to_versioned_hash`. */
  private val versionedHash = BlobVersionedHash(
    ByteString(0x01.toByte) ++ ByteString(crypto.sha256(commitment).drop(1))
  )

  private def frameTx(hashes: List[BlobVersionedHash]): SignedTransaction =
    SignedTransaction(
      FrameTransaction(
        chainId = BigInt(11155111),
        frameNonce = FrameNonce.Account(7),
        sender = Address(ByteString(Array.fill[Byte](20)(0x51))),
        frames = Vector(Frame(Frame.ModeSender, 0, None, 50000, 0, 0, ByteString(0xab.toByte))),
        maxFee = BigInt(10).pow(15),
        maxPriorityFeePerGas = 1,
        blobVersionedHashes = hashes
      )
    )

  private val blobFrame = frameTx(List(versionedHash))
  private val plainFrame = frameTx(Nil)

  private def payload(stx: SignedTransaction): RLPEncodeable = FrameTransaction.payload(
    stx.tx.asInstanceOf[FrameTransaction]
  )

  private def typed(items: RLPEncodeable*): Array[Byte] =
    Array(FrameTransaction.Type) ++ rlp.encode(RLPList(items*))

  /** The EIP-7594 network form of `stx`. */
  private def wrapped(stx: SignedTransaction, cs: RLPEncodeable = commitments, bs: RLPEncodeable = blobs): Array[Byte] =
    typed(payload(stx), version, bs, cs, cellProofs)

  private def plain(stx: SignedTransaction): Array[Byte] = stx.toBytes

  private def poolWrap(txWireBytes: Array[Byte]*): Array[Byte] =
    rlp.encode(RLPList(RLPValue(Array(1.toByte)), RLPList(txWireBytes.map(RLPValue.apply)*)))

  "a blob-carrying frame tx in PooledTransactions" should "decode from its EIP-7594 wrapper and keep the network form" in {
    val form = wrapped(blobFrame)
    val decoded = poolWrap(form).toPooledTransactions
    decoded.txs.map(_.hash) shouldBe Seq(blobFrame.hash)
    decoded.txs.head.tx shouldBe blobFrame.tx
    decoded.blobTxRawBytes.get(blobFrame.hash.value).map(_.toSeq) shouldBe Some(form.toSeq)
  }

  it should "be served in the same bytes it arrived in" in {
    val wire = poolWrap(wrapped(blobFrame))
    PooledTransactionsEnc(wire.toPooledTransactions).toBytes.toSeq shouldBe wire.toSeq
  }

  it should "be refused without its sidecar, as missing" in {
    val thrown = intercept[RuntimeException](poolWrap(plain(blobFrame)).toPooledTransactions)
    thrown.getMessage should include("missing sidecar")
  }

  it should "be refused in the EIP-4844 four-item wrapper, which EIP-8141 does not name" in {
    val oneProof = RLPList(cellProofs.asInstanceOf[RLPList].items.head)
    val thrown = intercept[RuntimeException](
      poolWrap(typed(payload(blobFrame), blobs, commitments, oneProof)).toPooledTransactions
    )
    thrown.getMessage should include("EIP-7594")
  }

  it should "be refused with an unknown wrapper version" in {
    val thrown = intercept[RuntimeException](
      poolWrap(
        typed(payload(blobFrame), RLPValue(Array(2.toByte)), blobs, commitments, cellProofs)
      ).toPooledTransactions
    )
    thrown.getMessage should include("wrapper version")
  }

  it should "be refused when a commitment does not hash to its versioned hash" in {
    val zeroed = RLPList(RLPValue(new Array[Byte](48)))
    val thrown = intercept[RuntimeException](poolWrap(wrapped(blobFrame, cs = zeroed)).toPooledTransactions)
    thrown.getMessage should include("does not match versioned hash 0")
  }

  it should "be refused with more commitments than versioned hashes" in {
    val doubled = RLPList(commitments.asInstanceOf[RLPList].items ++ commitments.asInstanceOf[RLPList].items*)
    val thrown = intercept[RuntimeException](poolWrap(wrapped(blobFrame, cs = doubled)).toPooledTransactions)
    thrown.getMessage should include("2 commitments for 1 versioned hashes")
  }

  it should "decode in eth/72's blob-less form, its commitments still checked (EIP-8070)" in {
    val blobless = wrapped(blobFrame, bs = RLPList())
    poolWrap(blobless).toPooledTransactions.txs.map(_.hash) shouldBe Seq(blobFrame.hash)
    val mismatched = wrapped(blobFrame, cs = RLPList(RLPValue(new Array[Byte](48))), bs = RLPList())
    intercept[RuntimeException](poolWrap(mismatched).toPooledTransactions).getMessage should include(
      "does not match versioned hash 0"
    )
  }

  it should "travel beside a type-3 blob tx, each keeping its own network form" in {
    val type3Form = Array(0x03.toByte) ++ rlp.encode(RLPList(vectorItems*))
    val frameForm = wrapped(blobFrame)
    val decoded = poolWrap(type3Form, frameForm).toPooledTransactions
    decoded.txs should have size 2
    decoded.blobTxRawBytes.values.map(_.toSeq).toSet shouldBe Set(type3Form.toSeq, frameForm.toSeq)
  }

  "a frame tx with no blob versioned hashes in PooledTransactions" should "travel plain" in {
    val decoded = poolWrap(plain(plainFrame)).toPooledTransactions
    decoded.txs.map(_.hash) shouldBe Seq(plainFrame.hash)
    decoded.blobTxRawBytes shouldBe empty
  }

  it should "be refused in a wrapper" in {
    val thrown = intercept[RuntimeException](
      poolWrap(typed(payload(plainFrame), version, RLPList(), RLPList(), RLPList())).toPooledTransactions
    )
    thrown.getMessage should include("no blob versioned hashes")
  }

  "the eth/72 cell helpers" should "strip and restore a frame tx's blobs, keeping its type byte" in {
    val full = ByteString(wrapped(blobFrame))
    val stripped = BlobCells.stripBlobs(full).toOption.get
    stripped.head shouldBe FrameTransaction.Type
    val sidecar = BlobSidecar.fromNetworkForm(full.toArray).toOption.get
    sidecar.version shouldBe BlobSidecar.Version1
    BlobCells.withBlobs(stripped, sidecar.blobs) shouldBe Right(full)
  }

  "toSignedTransactionWithSidecar" should "decode a wrapped blob-carrying frame tx and keep its network form" in {
    val form = wrapped(blobFrame)
    val (stx, raw) = form.toSignedTransactionWithSidecar
    stx.hash shouldBe blobFrame.hash
    raw.map(_.toSeq) shouldBe Some(form.toSeq)
  }

  it should "decode a plain frame tx with no network form" in {
    val (stx, raw) = plain(plainFrame).toSignedTransactionWithSidecar
    stx.hash shouldBe plainFrame.hash
    raw shouldBe None
  }

  it should "refuse a wrapper on a frame tx with no blob versioned hashes" in {
    val form = typed(payload(plainFrame), version, RLPList(), RLPList(), RLPList())
    intercept[RuntimeException](form.toSignedTransactionWithSidecar).getMessage should include(
      "no blob versioned hashes"
    )
  }

  "toSignedTransaction, engine_newPayload's decoder" should "decode a blob-carrying frame tx only in its plain form" in {
    plain(blobFrame).toSignedTransaction.hash shouldBe blobFrame.hash
    // A payload and a block body carry the plain TransactionPayload (EIP-8141 "Networking").
    an[Exception] should be thrownBy wrapped(blobFrame).toSignedTransaction
  }

  "a PooledTransactions message" should "encode a frame tx it holds no network form for as the plain payload" in {
    val msg = PooledTransactions(1, Seq(plainFrame))
    val encoded = PooledTransactionsEnc(msg).toBytes
    encoded.toSeq shouldBe poolWrap(plain(plainFrame)).toSeq
  }
