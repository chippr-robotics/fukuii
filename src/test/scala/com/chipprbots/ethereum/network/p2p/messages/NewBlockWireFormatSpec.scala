package com.chipprbots.ethereum.network.p2p.messages

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.crypto.ECDSASignature
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.BlobTransaction
import com.chipprbots.ethereum.domain.BlobVersionedHash
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeaderImplicits.BlockHeaderEnc
import com.chipprbots.ethereum.domain.GasAmount
import com.chipprbots.ethereum.domain.GasPrice
import com.chipprbots.ethereum.domain.LegacyTransaction
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.TransactionWithAccessList
import com.chipprbots.ethereum.domain.TransactionWithDynamicFee
import com.chipprbots.ethereum.network.p2p.ETH68MessageDecoder
import com.chipprbots.ethereum.network.p2p.ETH69MessageDecoder
import com.chipprbots.ethereum.network.p2p.ETH70MessageDecoder
import com.chipprbots.ethereum.network.p2p.ETH71MessageDecoder
import com.chipprbots.ethereum.network.p2p.ETH72MessageDecoder
import com.chipprbots.ethereum.network.p2p.MessageDecoder
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewBlock
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.NewBlock.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.PrefixedRLPEncodable
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue

/** EIP-2718 framing of typed transactions inside a `NewBlock` announcement.
  *
  * geth and core-geth decode a typed tx inside an RLP list only as one RLP byte string holding `type || payload`, and
  * refuse the bare `type || list` form (`errShortTypedTx`). NewBlock used to send the bare form.
  *
  * The golden items below are the transaction-list entries as geth's `Transaction.EncodeRLP` writes them, built
  * independently of the Scala encoder with a small reference RLP writer from the same field values.
  */
class NewBlockWireFormatSpec extends AnyFlatSpec with Matchers:

  private val to = Some(Address(42))
  private val sig = ECDSASignature(r = 1, s = 2, v = 1)

  private val legacyTx = SignedTransaction(
    LegacyTransaction(1, GasPrice(1), GasAmount(21000), to, 10, ByteString.empty),
    ECDSASignature(r = 1, s = 2, v = 27)
  )
  private val accessListTx = SignedTransaction(
    TransactionWithAccessList(1, 1, GasPrice(1), GasAmount(21000), to, 0, ByteString.empty, Nil),
    sig
  )
  private val dynamicFeeTx = SignedTransaction(
    TransactionWithDynamicFee(1, 1, 1, 2, GasAmount(21000), to, 0, ByteString.empty, Nil),
    sig
  )
  // A block carries a blob tx in its canonical form (no sidecar), which is also what NewBlock carries per geth.
  private val blobTx = SignedTransaction(
    BlobTransaction(
      1,
      1,
      1,
      2,
      GasAmount(21000),
      to,
      0,
      ByteString.empty,
      Nil,
      3,
      List(BlobVersionedHash(ByteString((1 +: (0 until 31)).map(_.toByte).toArray)))
    ),
    sig
  )

  private val goldenItems: Seq[(SignedTransaction, String)] = Seq(
    legacyTx -> "df010182520894000000000000000000000000000000000000002a0a801b0102",
    accessListTx -> "a301e101010182520894000000000000000000000000000000000000002a8080c0010102",
    dynamicFeeTx -> "a402e20101010282520894000000000000000000000000000000000000002a8080c0010102",
    blobTx -> ("b84803f8450101010282520894000000000000000000000000000000000000002a8080c003e1a0" +
      "01000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e010102")
  )

  private val totalDifficulty = BigInt(12345)

  private def newBlock(txs: Seq[SignedTransaction]): NewBlock =
    NewBlock(Block(Fixtures.Blocks.ValidBlock.header, BlockBody(txs, Nil)), totalDifficulty)

  private def txItems(bytes: Array[Byte]): Seq[rlp.RLPEncodeable] =
    rlp.rawDecode(bytes) match
      case RLPList(RLPList(_, txs: RLPList, _: RLPList), RLPValue(_)) => txs.items
      case other => fail(s"expected [[header, txs, uncles], td], got $other")

  private val allTxs = goldenItems.map(_._1)

  "NewBlock encoding" should "match geth's transaction-list entries byte for byte" in {
    val items = txItems(newBlock(allTxs).toBytes)

    items should have size goldenItems.size.toLong
    items.zip(goldenItems).foreach { case (item, (_, golden)) =>
      Hex.toHexString(rlp.encode(item)) shouldBe golden
    }
  }

  it should "frame each typed tx as one RLP byte string and leave a legacy tx as a list" in {
    val items = txItems(newBlock(allTxs).toBytes)

    items.head shouldBe a[RLPList]
    items.tail.foreach(_ shouldBe a[RLPValue])
    items.tail.map(_.asInstanceOf[RLPValue].bytes.head.toInt) shouldBe Seq(1, 2, 3)
  }

  it should "round-trip legacy, 2930, 1559 and 4844 transactions" in {
    val decoded = newBlock(allTxs).toBytes.toNewBlock

    decoded.block.body.transactionList.map(_.hash) shouldBe allTxs.map(_.hash)
    decoded.block.header shouldBe Fixtures.Blocks.ValidBlock.header
    decoded.totalDifficulty shouldBe totalDifficulty
  }

  it should "still decode the bare `type || list` form sent by earlier releases" in {
    val bareTxs = allTxs.map { stx =>
      import ETHPackets.SignedTransactions.*
      stx.toRLPEncodable
    }
    val bare = RLPList(
      RLPList(
        Fixtures.Blocks.ValidBlock.header.toRLPEncodable,
        RLPList(bareTxs*),
        RLPList()
      ),
      RLPValue(totalDifficulty.toByteArray.dropWhile(_ == 0))
    )
    bareTxs.tail.foreach(_ shouldBe a[PrefixedRLPEncodable])

    val decoded = rlp.encode(bare).toNewBlock

    decoded.block.body.transactionList.map(_.hash) shouldBe allTxs.map(_.hash)
  }

  private val decoders: Seq[(String, MessageDecoder)] = Seq(
    "ETH68" -> ETH68MessageDecoder,
    "ETH69" -> ETH69MessageDecoder,
    "ETH70" -> ETH70MessageDecoder,
    "ETH71" -> ETH71MessageDecoder,
    "ETH72" -> ETH72MessageDecoder
  )

  decoders.foreach { case (name, decoder) =>
    it should s"encode with string-wrapped typed txs and decode through the $name decoder" in {
      val msg = newBlock(allTxs)
      val wire = msg.toBytes

      txItems(wire).tail.foreach(_ shouldBe a[RLPValue])
      decoder.fromBytes(Codes.NewBlockCode, wire) match
        case Right(NewBlock(block, td)) =>
          block.body.transactionList.map(_.hash) shouldBe allTxs.map(_.hash)
          td shouldBe totalDifficulty
        case other => fail(s"$name did not decode NewBlock: $other")
    }
  }
