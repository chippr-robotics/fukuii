package com.chipprbots.ethereum.network.p2p.messages

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

import org.apache.pekko.util.ByteString

import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.Using

import org.bouncycastle.util.encoders.Hex
import org.json4s.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.codec.ReceiptCodecs.decodeFrameTxReceiptPayload
import com.chipprbots.ethereum.blockchain.sync.codec.ReceiptCodecs.toEth69Receipt
import com.chipprbots.ethereum.consensus.validators.std.MptListValidator
import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.EestBlockchainReplay
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
import com.chipprbots.ethereum.network.p2p.ETH69MessageDecoder
import com.chipprbots.ethereum.network.p2p.ETH70MessageDecoder
import com.chipprbots.ethereum.network.p2p.ETH71MessageDecoder
import com.chipprbots.ethereum.network.p2p.ETH72MessageDecoder
import com.chipprbots.ethereum.network.p2p.MessageDecoder
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPEncodeable
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.testing.Tags.*

/** A block's EIP-8141 frame transaction receipts over the eth wire (backlog B-906, spec 033 T009): the `Receipts`
  * message of eth/69, eth/70, eth/71 and eth/72 carries them; the receiving side decodes them and the list must hash to
  * the header's `receiptsRoot`.
  *
  * Reference: go-ethereum hegota-devnet-0 @ 94a7e8fa. `eth/protocols/eth/receipt.go` writes a frame receipt as
  * `[txType, gasUsed, payer, frameReceipts]` (`Receipt.EncodeRLP`; `newReceipt` takes `gasUsed`, `payer` and
  * `frameReceipts` from the receipt's storage encoding, whose frames are the consensus encoding `[status, [execution,
  * state], logs]`), and `encodeForHash` hashes it as `0x06 || rlp([gasUsed, payer, frameReceipts])`, with no bloom. Its
  * decoder (`decodeFrame`, `frameReceiptsLogsSize`) requires a 20-byte payer, a list of frames, and in each frame a
  * `uint64` status, a two-item `uint64` gas list, a logs list and nothing else.
  *
  * A receipt that does not decode is a [[com.chipprbots.ethereum.network.p2p.MessageDecoder]] or `toEth69Receipt`
  * exception here, which `ChainDownloader` turns into a blacklisted peer and a re-queued block (`ChainDownloaderSpec`).
  */
class FrameReceiptWireSpec extends AnyFlatSpec with Matchers:

  // The payer is not the sender: the receipt does not name the sender at all.
  private val payer = Address(ByteString(Array.fill[Byte](20)(0xaa.toByte)))
  private val logAddress0 = Address(ByteString(Array.fill[Byte](20)(0xbb.toByte)))
  private val logAddress1 = Address(ByteString(Array.fill[Byte](20)(0xdd.toByte)))
  private val topic = ByteString(Array.fill[Byte](32)(0xcc.toByte))
  private val log0 = TxLogEntry(logAddress0, Seq(topic), ByteString(Array[Byte](1, 2)))
  private val log1 = TxLogEntry(logAddress1, Nil, ByteString.empty)

  // frame 0: success, gas [21000, 5], one log with a topic and data
  // frame 1: failed, gas [7, 0], no logs
  // frame 2: skipped (atomic batch), gas [0, 0], one log with neither topic nor data
  private val frameReceipt = FrameTxReceipt(
    BigInt(30000),
    payer,
    Vector(
      FrameReceipt(FrameReceipt.Success, BigInt(21000), BigInt(5), Seq(log0)),
      FrameReceipt(FrameReceipt.Failure, BigInt(7), BigInt(0), Nil),
      FrameReceipt(FrameReceipt.Skipped, BigInt(0), BigInt(0), Seq(log1))
    )
  )

  private val legacy = LegacyReceipt(SuccessOutcome, BigInt(21000), BloomFilter.Empty, Nil)

  // The wire form, derived by hand from go-ethereum's `Receipt.EncodeRLP` for a frame receipt:
  //   list( uint(6), uint(gasUsed), bytes(payer), frameReceipts )     frameReceipts = list( frame... )
  //   frame = list( uint(status), list( uint(execution), uint(state) ), list( log... ) )
  //   log   = list( bytes(address), list( bytes(topic)... ), bytes(data) )          (go-ethereum types.Log)
  //
  // log 0:   94 bb*20                      address, 21 bytes
  //          e1 a0 cc*32                   topics: one 32-byte string (33 bytes -> list header e1)
  //          82 0102                       data
  //          payload 21 + 34 + 3 = 58 -> f8 3a
  // frame 0: 01                            status 1
  //          c4 82 5208 05                 gas [21000, 5]
  //          f8 3c <log 0>                 logs: one log of 60 bytes -> payload 60 -> f8 3c
  //          payload 1 + 5 + 62 = 68 -> f8 44
  // frame 1: 80                            status 0 (zero is the empty string)
  //          c2 07 80                      gas [7, 0]
  //          c0                            no logs
  //          payload 5 -> c5
  // log 1:   94 dd*20  c0  80              address, no topics, empty data; payload 23 -> d7
  // frame 2: 02  c2 80 80  d8 <log 1>      status 2, gas [0, 0], logs payload 24 -> d8
  //          payload 1 + 3 + 25 = 29 -> dd
  // frames:  payload 70 + 6 + 30 = 106 -> f8 6a
  // receipt: 06                            tx type
  //          82 7530                       gasUsed 30000
  //          94 aa*20                      payer
  //          f8 6a <frames>
  //          payload 1 + 3 + 21 + 108 = 133 -> f8 85
  private val log0Hex = "f83a" + "94" + "bb" * 20 + "e1a0" + "cc" * 32 + "820102"
  private val log1Hex = "d7" + "94" + "dd" * 20 + "c0" + "80"
  private val frame0Hex = "f844" + "01" + "c482520805" + "f83c" + log0Hex
  private val frame1Hex = "c5" + "80" + "c20780" + "c0"
  private val frame2Hex = "dd" + "02" + "c28080" + "d8" + log1Hex
  private val framesHex = "f86a" + frame0Hex + frame1Hex + frame2Hex
  private val wireReceiptHex = "f885" + "06" + "827530" + "94" + "aa" * 20 + framesHex

  // The consensus form (what the receipts root hashes, and what go-ethereum's `encodeForHash` writes): the same
  // [gasUsed, payer, frames] under the type byte, without the leading txType item: 06 || f884 <827530 payer frames>.
  private val consensusReceiptHex = "06" + "f884" + "827530" + "94" + "aa" * 20 + framesHex

  private def root(receipts: Seq[Receipt]): TrieRoot =
    val trie = MerklePatriciaTrie[Int, Receipt](StateStorage.getReadOnlyStorage(EphemDataSource()))(using
      MptListValidator.intByteArraySerializable,
      Receipt.byteArraySerializable
    )
    TrieRoot(ByteString(receipts.zipWithIndex.foldLeft(trie)((t, r) => t.put(r._2, r._1)).getRootHash))

  private def hex(bytes: Array[Byte]): String = Hex.toHexString(bytes)

  private def blockList(items: Seq[RLPEncodeable]): RLPList = RLPList(items*)

  private def wireItem(receipt: Receipt): RLPEncodeable = ETHPackets.ReceiptBloomFreeEnc(receipt).toRLPEncodable

  private def receipts69Bytes(blocks: Seq[Seq[Receipt]]): Array[Byte] =
    ETHPackets.Receipts69
      .Receipts69Enc(
        ETHPackets.Receipts69(BigInt(7), RLPList(blocks.map(b => blockList(b.map(wireItem)))*))
      )
      .toBytes

  private def receipts70Bytes(blocks: Seq[Seq[Receipt]], incomplete: Boolean): Array[Byte] =
    ETHPackets.Receipts70
      .Receipts70Enc(
        ETHPackets.Receipts70(BigInt(7), incomplete, RLPList(blocks.map(b => blockList(b.map(wireItem)))*))
      )
      .toBytes

  /** The receipts a `Receipts` message carries, decoded as `ChainDownloader` does, block by block. */
  private def decodedBlocks(rl: RLPList): Seq[Seq[Receipt]] =
    rl.items.map {
      case block: RLPList => block.items.map(_.toEth69Receipt)
      case other          => fail(s"block receipts are not a list: $other")
    }

  private val receiptsDecoders: Seq[(String, MessageDecoder)] = Seq(
    "eth/69" -> ETH69MessageDecoder,
    "eth/70" -> ETH70MessageDecoder,
    "eth/71" -> ETH71MessageDecoder,
    "eth/72" -> ETH72MessageDecoder
  )

  "a frame transaction receipt on the eth wire" should "be the go-ethereum bytes: [6, gasUsed, payer, frames]" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    hex(rlp.encode(wireItem(frameReceipt))) shouldBe wireReceiptHex
    hex(frameReceipt.toBytesForRoot) shouldBe consensusReceiptHex
    // and it reads back to the same receipt
    rlp.rawDecodeExact(Hex.decode(wireReceiptHex)).toEth69Receipt shouldBe frameReceipt
  }

  it should "survive Receipts (eth/69, eth/70, eth/71, eth/72) with its receipts root, beside other types" taggedAs (
    UnitTest,
    NetworkTest,
    ConsensusTest
  ) in {
    val block = Seq[Receipt](legacy, frameReceipt, Type02Receipt(legacy), frameReceipt)
    val expectedRoot = root(block)
    val sent69 = receipts69Bytes(Seq(block, Seq(frameReceipt)))
    val sent70 = receipts70Bytes(Seq(block, Seq(frameReceipt)), incomplete = false)

    for (version, decoder) <- receiptsDecoders do
      withClue(version) {
        val (bytes, items) =
          if version == "eth/69" then (sent69, "69") else (sent70, "70")
        val decoded: Seq[Seq[Receipt]] = decoder.fromBytes(Codes.ReceiptsCode, bytes) match
          case Right(m: ETHPackets.Receipts69) if items == "69" => decodedBlocks(m.receiptsForBlocks)
          case Right(m: ETHPackets.Receipts70) if items == "70" => decodedBlocks(m.receiptsForBlocks)
          case other                                            => fail(s"unexpected decode: $other")
        decoded shouldBe Seq(block, Seq(frameReceipt))
        // the receipts root re-derived from the decoded list is the one derived from the originals
        root(decoded.head) shouldBe expectedRoot
        root(decoded(1)) shouldBe root(Seq(frameReceipt))
        MptListValidator
          .isValid[Receipt](expectedRoot.value.toArray, decoded.head, Receipt.byteArraySerializable)
          .shouldBe(true)
      }
  }

  it should "carry a frame receipt of a truncated block in eth/70 (lastBlockIncomplete) as it carries a whole one" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val first = Seq[Receipt](frameReceipt)
    ETH70MessageDecoder.fromBytes(Codes.ReceiptsCode, receipts70Bytes(Seq(first), incomplete = true)) match
      case Right(m: ETHPackets.Receipts70) =>
        m.lastBlockIncomplete shouldBe true
        decodedBlocks(m.receiptsForBlocks) shouldBe Seq(first)
      case other => fail(s"unexpected decode: $other")
  }

  // ── a malformed frame receipt is refused, rule by rule (go-ethereum's decodeFrame / frameReceiptsLogsSize) ──────

  private def uintItem(v: Long): RLPValue =
    if v == 0 then RLPValue(Array.emptyByteArray) else RLPValue(BigInt(v).toByteArray.dropWhile(_ == 0))
  private val sixItem = RLPValue(Array[Byte](6))
  private val payerItem = RLPValue(payer.toArray)
  private val goodGas = RLPList(uintItem(100), uintItem(0))
  private val goodFrame = RLPList(uintItem(1), goodGas, RLPList())

  private def refused(item: RLPEncodeable): Unit =
    an[Exception] should be thrownBy item.toEth69Receipt
    // and through the message decoder the receipt is only a block-list item, so a block's receipts fail as one
    val message = ETHPackets.Receipts69.Receipts69Enc(ETHPackets.Receipts69(BigInt(1), RLPList(RLPList(item)))).toBytes
    ETH69MessageDecoder.fromBytes(Codes.ReceiptsCode, message) match
      case Right(m: ETHPackets.Receipts69) => an[Exception] should be thrownBy decodedBlocks(m.receiptsForBlocks)
      case other                           => fail(s"expected the envelope to decode, got $other")

  it should "be refused with a payer that is not 20 bytes" taggedAs (UnitTest, NetworkTest) in {
    refused(RLPList(sixItem, uintItem(1), RLPValue(payer.toArray.drop(1)), RLPList(goodFrame)))
    refused(RLPList(sixItem, uintItem(1), RLPValue(payer.toArray :+ 1.toByte), RLPList(goodFrame)))
    refused(RLPList(sixItem, uintItem(1), RLPValue(Array.emptyByteArray), RLPList(goodFrame)))
    refused(RLPList(sixItem, uintItem(1), RLPList(), RLPList(goodFrame)))
  }

  it should "be refused with a frame list that is not a list, or with junk after it" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    refused(RLPList(sixItem, uintItem(1), payerItem, RLPValue(Array[Byte](1))))
    refused(RLPList(sixItem, uintItem(1), payerItem, RLPList(goodFrame), RLPList()))
    refused(RLPList(sixItem, uintItem(1), payerItem))
  }

  it should "be refused with a malformed frame" taggedAs (UnitTest, NetworkTest) in {
    def withFrame(frame: RLPEncodeable) = RLPList(sixItem, uintItem(1), payerItem, RLPList(frame))
    refused(withFrame(RLPList(uintItem(1), goodGas))) // no logs
    refused(withFrame(RLPList(uintItem(1), goodGas, RLPList(), RLPList()))) // junk at the end of the frame
    refused(withFrame(RLPList(uintItem(1), uintItem(100), RLPList()))) // gas is not a pair
    refused(withFrame(RLPList(uintItem(1), RLPList(uintItem(100)), RLPList()))) // gas pair of one
    refused(withFrame(RLPList(uintItem(1), RLPList(uintItem(1), uintItem(2), uintItem(3)), RLPList()))) // of three
    refused(withFrame(RLPList(uintItem(1), goodGas, RLPValue(Array[Byte](1))))) // logs not a list
    refused(withFrame(RLPList(RLPList(), goodGas, RLPList()))) // status a list
    refused(withFrame(RLPList(uintItem(3), goodGas, RLPList()))) // status is none of failed, success, skipped
    refused(withFrame(RLPValue(Array[Byte](1)))) // the frame is a string
    refused(withFrame(RLPList(uintItem(1), goodGas, RLPList(RLPValue(Array[Byte](1)))))) // a log that is a string
  }

  it should "be refused with an integer that is not canonical or wider than uint64" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val wide = RLPValue(Array.fill[Byte](9)(1)) // go-ethereum SplitUint64: at most 8 bytes
    val leadingZero = RLPValue(Array[Byte](0, 1))
    def receiptWith(cumulative: RLPEncodeable, gas: RLPList) =
      RLPList(sixItem, cumulative, payerItem, RLPList(RLPList(uintItem(1), gas, RLPList())))
    // the controls: the widest uint64 is read, and the payload's own (stored-form) reader would take the wide one
    rlp.rawDecodeExact(rlp.encode(receiptWith(RLPValue(Array.fill[Byte](8)(1)), goodGas))).toEth69Receipt
    decodeFrameTxReceiptPayload(RLPList(wide, payerItem, RLPList(goodFrame))).cumulativeGasUsed should be > BigInt(0)
    refused(receiptWith(wide, goodGas))
    refused(receiptWith(uintItem(1), RLPList(wide, uintItem(0))))
    refused(receiptWith(uintItem(1), RLPList(uintItem(0), wide)))
    refused(receiptWith(leadingZero, goodGas))
    refused(receiptWith(uintItem(1), RLPList(leadingZero, uintItem(0))))
    refused(receiptWith(RLPList(), goodGas))
  }

  it should "be refused as a frame receipt of another transaction type, and the reverse" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    // the frame shape under a type that is not 6, and the legacy four-item shape under type 6
    refused(RLPList(RLPValue(Array[Byte](2)), uintItem(1), payerItem, RLPList(goodFrame)))
    refused(RLPList(sixItem, uintItem(1), uintItem(21000), RLPList()))
    refused(RLPList(RLPValue(Array[Byte](0x86.toByte)), uintItem(1), payerItem, RLPList(goodFrame)))
  }

  // ── the tests-hegota-devnet corpus: every frame receipt a block leaves crosses the wire and re-hashes ────────

  private def setting(name: String): Option[String] =
    sys.props.get(s"eest.${name.toLowerCase}").orElse(sys.env.get(s"EEST_$name")).filter(_.nonEmpty)

  it should "re-derive the header's receipts root after the wire, for every Bogota fixture block (EEST_FIXTURES)" taggedAs (
    EthereumTest,
    SlowTest,
    ConsensusTest
  ) in {
    val root = setting("FIXTURES").map(Paths.get(_)).getOrElse(cancel("no corpus configured: set EEST_FIXTURES"))
    assert(Files.isDirectory(root), s"EEST_FIXTURES=$root is not a directory")
    val filter = setting("FILTER").map(_.r)
    val files: Seq[Path] = Using.resource(Files.walk(root)) { walk =>
      walk.iterator.asScala
        .filter(p => Files.isRegularFile(p) && p.toString.endsWith(".json"))
        .filter(p => root.relativize(p).toString.contains("for_bogota/"))
        .filter(p => root.relativize(p).toString.contains("eip8141_frame_transactions"))
        .filter(p => filter.forall(_.findFirstIn(root.relativize(p).toString).isDefined))
        .toSeq
        .sortBy(_.toString)
    }
    withClue(s"no frame transaction fixtures under $root: ")(files should not be empty)
    KzgTestSetup.ensureLoaded()

    val frameBlocks = new java.util.concurrent.atomic.AtomicLong
    val frameReceipts = new java.util.concurrent.atomic.AtomicLong
    val problems = new ConcurrentLinkedQueue[String]()

    def overTheWire(block: Block, receipts: Seq[Receipt]): Seq[String] =
      if !receipts.exists(_.isInstanceOf[FrameTxReceipt]) then Nil
      else
        frameBlocks.incrementAndGet()
        frameReceipts.addAndGet(receipts.count(_.isInstanceOf[FrameTxReceipt]))
        val want = block.header.receiptsRoot.value.toArray
        def check(version: String, back: Try[Seq[Receipt]]): Seq[String] = back.toEither match
          case Left(e) => Seq(s"$version: receipts do not decode: $e")
          case Right(got) =>
            Seq(
              Option.unless(got == receipts)(s"$version: decoded receipts differ from the executed ones"),
              Option.unless(MptListValidator.isValid[Receipt](want, got, Receipt.byteArraySerializable))(
                s"$version: decoded receipts do not hash to the header's receiptsRoot"
              )
            ).flatten
        val via69 = Try {
          ETH69MessageDecoder.fromBytes(Codes.ReceiptsCode, receipts69Bytes(Seq(receipts))) match
            case Right(m: ETHPackets.Receipts69) => decodedBlocks(m.receiptsForBlocks).head
            case other                           => throw new RuntimeException(s"unexpected decode $other")
        }
        val via70 = Try {
          ETH70MessageDecoder.fromBytes(Codes.ReceiptsCode, receipts70Bytes(Seq(receipts), incomplete = false)) match
            case Right(m: ETHPackets.Receipts70) => decodedBlocks(m.receiptsForBlocks).head
            case other                           => throw new RuntimeException(s"unexpected decode $other")
        }
        check("eth/69", via69) ++ check("eth/70", via70)

    var counter = 0
    val factory: java.util.concurrent.ThreadFactory = (r: Runnable) =>
      counter += 1
      new Thread(null, r, s"frame-receipt-wire-$counter", 64L * 1024 * 1024)
    val pool = Executors.newFixedThreadPool(math.min(4, Runtime.getRuntime.availableProcessors), factory)
    files.foreach { file =>
      pool.execute { () =>
        val relative = root.relativize(file).toString
        try
          parse(Files.readString(file)) match
            case JObject(tests) =>
              tests.foreach { case (name, t) =>
                val found =
                  try EestBlockchainReplay.replay(t, EestBlockchainReplay.Unobserved, overTheWire)
                  catch case e: Throwable => Seq(s"threw $e")
                found.foreach(d => problems.add(s"$relative :: $name: $d"))
              }
            case _ => problems.add(s"$relative: not a fixture object")
        catch case e: Throwable => problems.add(s"$relative: unreadable: $e")
      }
    }
    pool.shutdown()
    pool.awaitTermination(2, TimeUnit.HOURS) shouldBe true
    info(s"${files.size} files, ${frameBlocks.get} blocks with ${frameReceipts.get} frame receipts crossed the wire")
    problems.asScala.toSeq.sorted.take(20) shouldBe empty
    withClue("no block with a frame receipt was replayed: ")(frameBlocks.get should be > 0L)
  }

  extension (r: FrameTxReceipt) private def toBytesForRoot: Array[Byte] = Receipt.byteArraySerializable.toBytes(r)
