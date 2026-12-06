package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.util.ByteString

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPEncodeable
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** B-665: the `size` of an Engine-API node's pending block is go-ethereum's, whose pending header has no beacon root.
  *
  * go-ethereum's header encoder (core/types/gen_header_rlp.go) writes a nil `ParentBeaconRoot` as `0x80` when a later
  * optional field is set (`RequestsHash`, `BlockAccessListHash`, `SlotNumber`) and leaves it out when none is. This
  * node's header carries the zero hash there (`0xa0` and 32 bytes). The sizes below are worked out by hand, field by
  * field, and checked against an encoding of go-ethereum's header made with the RLP encoder.
  */
// scalastyle:off magic.number
class EnginePendingSizeSpec extends AnyWordSpec with Matchers:

  given BlockchainConfig = Config.blockchains.blockchainConfig

  private val zero32 = ByteString(new Array[Byte](32))
  private val hash32 = ByteString(Array.fill(32)(0x11.toByte))

  /** Block 1: every hash 32 bytes, a 256-byte bloom, difficulty 0, gas limit 30,000,000 (4 bytes), gas used 0,
    * timestamp 10, extra data "fukuii" (6 bytes), base fee 7, blob gas 0 and 0, the zero beacon root. Its header's
    * payload, beacon root left out: 33 x 2 + 21 + 33 x 3 + 259 + 1 + 1 + 5 + 1 + 1 + 7 + 33 + 9 + 1 + 33 + 1 + 1 = 539.
    */
  private def header(extraFields: HeaderExtraFields, extraData: ByteString = ByteString("fukuii".getBytes)) =
    BlockHeader(
      parentHash = BlockHash(hash32),
      ommersHash = BlockHash(BlockHeader.EmptyOmmers),
      beneficiary = ByteString(Array.fill(20)(0x22.toByte)),
      stateRoot = TrieRoot(hash32),
      transactionsRoot = TrieRoot(BlockHeader.EmptyMpt),
      receiptsRoot = TrieRoot(BlockHeader.EmptyMpt),
      logsBloom = BloomFilter.Empty,
      difficulty = Difficulty.Zero,
      number = BlockNumber(1),
      gasLimit = GasAmount(30_000_000),
      gasUsed = GasAmount(0),
      unixTimestamp = Timestamp(10),
      extraData = extraData,
      mixHash = BlockHash(zero32),
      nonce = ByteString(new Array[Byte](8)),
      extraFields = extraFields
    )

  private val cancun = HefPostCancun(BigInt(7), BlockHeader.EmptyMpt, BigInt(0), BigInt(0), zero32)
  private val prague = HefPostPrague(BigInt(7), BlockHeader.EmptyMpt, BigInt(0), BigInt(0), zero32, hash32)
  private val amsterdam = HefPostAmsterdam(
    BigInt(7),
    BlockHeader.EmptyMpt,
    BigInt(0),
    BigInt(0),
    zero32,
    requestsHash = hash32,
    blockAccessListHash = hash32,
    slotNumber = BigInt(1)
  )

  private def block(fields: HeaderExtraFields, withdrawals: Seq[Withdrawal] = Nil, extraData: Int = 6): Block =
    Block(
      header(fields, ByteString(Array.fill(extraData)(0x66.toByte))),
      BlockBody(Nil, Nil, withdrawals = Some(withdrawals))
    )

  private def items(encodeable: RLPEncodeable): Seq[RLPEncodeable] = encodeable match
    case list: RLPList => list.items
    case other         => fail(s"not a list: $other")

  /** go-ethereum's encoding of `block` with a nil beacon root, by its encoder's rule: `0x80` in the field's place when
    * a later optional field is set, nothing when it is the last.
    */
  private def gethEncoding(block: Block): Array[Byte] =
    val headerItems = items(BlockHeaderImplicits.BlockHeaderEnc(block.header).toRLPEncodable)
    headerItems(19) match
      case RLPValue(bytes) => ByteString(bytes) shouldBe zero32 // the beacon root is the 20th field
      case other           => fail(s"field 19 is $other")
    val gethHeader =
      if headerItems.size > 20 then headerItems.updated(19, RLPValue(Array.emptyByteArray)) else headerItems.take(19)
    val blockItems = items(Block.BlockEnc(block).toRLPEncodable)
    rlp.encode(RLPList((RLPList(gethHeader*) +: blockItems.tail)*))

  "The pending block's size" should {

    "be go-ethereum's at Cancun: the beacon root is the last field, 33 bytes go" taggedAs (UnitTest, RPCTest) in {
      val b = block(cancun)
      // ours: header payload 539 + 33 = 572, header 3 + 572 = 575; block payload 575 + 3 empty lists = 578, block 581
      Block.size(b) shouldBe 581L
      // go-ethereum: header 3 + 539 = 542; block payload 545, block 548
      EnginePendingSource.gethPendingSize(b) shouldBe 548L
      gethEncoding(b).length shouldBe 548
    }

    "be go-ethereum's at Prague: requestsHash follows, the root is 0x80, 32 bytes go" taggedAs (UnitTest, RPCTest) in {
      val b = block(prague)
      // ours: header payload 572 + 33 = 605, header 608; block 3 + 611 = 614
      Block.size(b) shouldBe 614L
      // go-ethereum: header payload 539 + 1 + 33 = 573, header 576; block 3 + 579 = 582
      EnginePendingSource.gethPendingSize(b) shouldBe 582L
      gethEncoding(b).length shouldBe 582
    }

    "be go-ethereum's at Amsterdam: the access-list hash and slot follow, 32 bytes go" taggedAs (UnitTest, RPCTest) in {
      val b = block(amsterdam)
      // ours: header payload 605 + 33 + 1 = 639, header 642; block 3 + 645 = 648
      Block.size(b) shouldBe 648L
      // go-ethereum: header payload 607, header 610; block 3 + 613 = 616
      EnginePendingSource.gethPendingSize(b) shouldBe 616L
      gethEncoding(b).length shouldBe 616
    }

    "follow the block's list prefix down when the block drops below 65,536 bytes of payload" taggedAs (
      UnitTest,
      RPCTest
    ) in {
      // a withdrawal of 25 bytes (list prefix, index 1, validator 1, a 21-byte address, amount 1)
      val withdrawal = Withdrawal(BigInt(1), BigInt(1), Address(ByteString(Array.fill(20)(0x33.toByte))), BigInt(1))
      var crossed = 0
      for
        fields <- Seq(cancun, prague)
        count <- 2594 to 2600
        extra <- 0 to 32
      do
        val b = block(fields, Seq.fill(count)(withdrawal), extra)
        val geth = gethEncoding(b)
        withClue(s"$fields, $count withdrawals, $extra bytes of extra data: ") {
          EnginePendingSource.gethPendingSize(b) shouldBe geth.length.toLong
        }
        val ours: Array[Byte] = Block.BlockEnc(b).toBytes
        // 0xfa: three length bytes (65,536 or more); 0xf9: two
        if (ours(0) & 0xff) == 0xfa && (geth(0) & 0xff) == 0xf9 then crossed += 1
      crossed should be > 0
    }

    "be the block's own where the header has no beacon root (before Cancun, an ETC block)" taggedAs (
      UnitTest,
      RPCTest
    ) in {
      val b = block(HefPostShanghai(BigInt(7), BlockHeader.EmptyMpt))
      EnginePendingSource.gethPendingSize(b) shouldBe Block.size(b)
      val pow = Block(header(HefEmpty), BlockBody(Nil, Nil))
      EnginePendingSource.gethPendingSize(pow) shouldBe Block.size(pow)
    }

    "be what eth_getBlockByNumber('pending') renders, and only for the pending block" taggedAs (UnitTest, RPCTest) in {
      val b = block(prague)
      BlockResponse(b, pendingBlock = true).size shouldBe BigInt(582)
      BlockResponse(b).size shouldBe BigInt(614)
    }
  }
