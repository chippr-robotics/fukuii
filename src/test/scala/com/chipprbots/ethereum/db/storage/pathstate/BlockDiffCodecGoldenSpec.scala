package com.chipprbots.ethereum.db.storage.pathstate

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32C

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 Track C, T065 and B-1145: the changeset records, byte for byte (data-model 4.2, 4.3). '''The format is a
  * one-way door''': these bytes are what a datadir holds, and a change to them raises the database's format number.
  *
  * The vectors are the files `baselines/changeset-v2-*.hex`, written by `ChangesetVectorsV2.java`, which shares no code
  * with the codec. Each is decoded and compared field by field with the construction of data-model 4.3, encoded again to
  * the same bytes, and its checksum derived here with `java.util.zip.CRC32C`. The further values (an empty record, the
  * three widths of a length, records of 200 entries over both tries) were computed by a third implementation, in Python.
  * The files `blockdiff-golden-v*.hex` are version 1's, which is refused.
  */
class BlockDiffCodecGoldenSpec extends AnyFlatSpec with Matchers:

  private val baselines: Path = Path.of("specs/018-storage-engine-consolidation/baselines")

  private def fill(byte: Int, length: Int = 32): ByteString = ByteString(Array.fill[Byte](length)(byte.toByte))

  private def vector(name: String): Array[Byte] =
    Hex.decode(Files.readString(baselines.resolve(s"$name.hex")).trim)

  private def crcOf(body: Array[Byte]): String =
    val crc = new CRC32C
    crc.update(body, 0, body.length)
    f"${crc.getValue}%08x"

  private def tail(record: Array[Byte]): String = Hex.toHexString(record.takeRight(4))

  // data-model 4.3
  private val one = BlockDiff(
    blockHash = fill(0x11),
    number = 1,
    parentHash = fill(0x22),
    preStateRoot = fill(0x33),
    postStateRoot = fill(0x44),
    changes = Map(PositionKey.AccountRoot -> Change(prior = None, next = Some(ByteString(0xc2, 0x01, 0x02))))
  )
  private val extension37 = ByteString(0xe4, 0x82, 0x00, 0xab, 0xa0) ++ fill(0xbb)
  private val two = BlockDiff(
    blockHash = fill(0x55),
    number = 2,
    parentHash = fill(0x11),
    preStateRoot = fill(0x44),
    postStateRoot = fill(0x66),
    changes = Map(PositionKey.at(Some(fill(0xaa)), NibblePath(0xa)) -> Change(prior = Some(extension37), next = None))
  )
  private val three = BlockDiff(
    blockHash = fill(0x77),
    number = 3,
    parentHash = fill(0x55),
    preStateRoot = fill(0x66),
    postStateRoot = fill(0x88),
    changes = Map.empty,
    incomplete = true
  )
  private val four = BlockDiff(
    blockHash = fill(0x99),
    number = 4,
    parentHash = fill(0x77),
    preStateRoot = fill(0x88),
    postStateRoot = fill(0xaa),
    changes = Map(
      PositionKey.at(Some(fill(0xaa)), NibblePath(0xa)) ->
        Change(prior = Some(extension37), next = Some(ByteString(0xf8, 0x20) ++ fill(0xcc)))
    )
  )

  private def undoKey(diff: BlockDiff): Array[Byte] = BlockDiffCodec.key(0x01, diff.number, diff.blockHash)
  private def redoKey(diff: BlockDiff): Array[Byte] = BlockDiffCodec.key(0x03, diff.number, diff.blockHash)

  /** What a reversal of `diff`'s block records. */
  private def redoOf(diff: BlockDiff): RedoRecord =
    RedoRecord(
      diff.blockHash,
      diff.number,
      diff.parentHash,
      diff.preStateRoot,
      diff.postStateRoot,
      diff.changes.view.mapValues(_.next).toMap
    )

  private val undos: Seq[(Int, BlockDiff, Int, String)] =
    Seq((1, one, 152, "c5cab25a"), (2, two, 218, "f880193f"), (3, three, 144, "fa504ad7"), (4, four, 222, "9c5bf05d"))
  private val redos: Seq[(Int, BlockDiff, Int, String)] =
    Seq((1, one, 152, "ac506aef"), (2, two, 180, "274fc953"), (4, four, 215, "9fed0f41"))

  "CRC32C" should "be the Castagnoli polynomial: its check value is e3069283" taggedAs UnitTest in {
    crcOf("123456789".getBytes("US-ASCII")) shouldBe "e3069283"
    f"${BlockDiffCodec.crc32c("123456789".getBytes("US-ASCII"), 0, 9)}%08x" shouldBe "e3069283"
  }

  undos.foreach { case (n, diff, length, crc) =>
    s"Golden undo vector $n" should s"be $length bytes ending in $crc, decode to the record of data-model 4.3, and encode back" taggedAs
      UnitTest in {
        val bytes = vector(s"changeset-v2-undo-$n")
        bytes.length shouldBe length
        tail(bytes) shouldBe crc
        crcOf(bytes.dropRight(4)) shouldBe crc

        BlockDiffCodec.decodeUndo(undoKey(diff), bytes) shouldBe Right(UndoRecord.of(diff))
        BlockDiffCodec.decodeHeader(0x01, undoKey(diff), bytes) shouldBe Right(UndoRecord.of(diff).header)
        Hex.toHexString(BlockDiffCodec.encode(diff)) shouldBe Hex.toHexString(bytes)
      }
  }

  redos.foreach { case (n, diff, length, crc) =>
    s"Golden redo vector $n" should s"be $length bytes ending in $crc, decode to the record of data-model 4.3, and encode back" taggedAs
      UnitTest in {
        val bytes = vector(s"changeset-v2-redo-$n")
        bytes.length shouldBe length
        tail(bytes) shouldBe crc
        crcOf(bytes.dropRight(4)) shouldBe crc

        BlockDiffCodec.decodeRedo(redoKey(diff), bytes) shouldBe Right(redoOf(diff))
        BlockDiffCodec.decodeHeader(0x03, redoKey(diff), bytes) shouldBe Right(UndoRecord.of(diff).header)
        Hex.toHexString(BlockDiffCodec.encode(redoOf(diff))) shouldBe Hex.toHexString(bytes)
        // an undo record is never read as a redo record, nor the other way round
        BlockDiffCodec.decodeUndo(undoKey(diff), bytes).left.map(_.reason) shouldBe
          Left(BlockDiffCodec.Rejection.KeyMismatch)
        BlockDiffCodec.decodeRedo(redoKey(diff), BlockDiffCodec.encode(diff)).left.map(_.reason) shouldBe
          Left(BlockDiffCodec.Rejection.KeyMismatch)
      }
  }

  private val storageEntry = "0221" + "aa" * 32 + "1a"

  "The golden vectors" should "be these fields, in this order" taggedAs UnitTest in {
    def header(kind: String, flags: String, number: String, hashes: String*): String =
      "02" + kind + flags + number + hashes.map(_ * 32).mkString
    val (n1, n2, n3, n4) = ("0000000000000001", "0000000000000002", "0000000000000003", "0000000000000004")
    val first = Seq("11", "22", "33", "44")
    val second = Seq("55", "11", "44", "66")
    val fourth = Seq("99", "77", "88", "aa")
    // version kind flags | number | hash parent pre post | count | tag klen key | shape | [prior] | [crc of the next]
    Hex.toHexString(vector("changeset-v2-undo-1")) shouldBe
      header("01", "00", n1, first*) + "01" + "010100" + "04" + "91d0ee6d" + "c5cab25a"
    Hex.toHexString(vector("changeset-v2-undo-2")) shouldBe
      header("01", "00", n2, second*) + "01" + storageEntry + "01" + "25e48200aba0" + "bb" * 32 + "f880193f"
    Hex.toHexString(vector("changeset-v2-undo-3")) shouldBe
      header("01", "02", n3, "77", "55", "66", "88") + "00" + "fa504ad7"
    Hex.toHexString(vector("changeset-v2-undo-4")) shouldBe
      header("01", "00", n4, fourth*) + "01" + storageEntry + "05" + "25e48200aba0" + "bb" * 32 + "fd40c97b" +
      "9c5bf05d"
    // the same, but for the kind | tag klen key | present | [next]
    Hex.toHexString(vector("changeset-v2-redo-1")) shouldBe
      header("03", "00", n1, first*) + "01" + "010100" + "01" + "03c20102" + "ac506aef"
    Hex.toHexString(vector("changeset-v2-redo-2")) shouldBe
      header("03", "00", n2, second*) + "01" + storageEntry + "00" + "274fc953"
    Hex.toHexString(vector("changeset-v2-redo-4")) shouldBe
      header("03", "00", n4, fourth*) + "01" + storageEntry + "01" + "22f820" + "cc" * 32 + "9fed0f41"
  }

  "The key of a record" should "be its kind, its block's number in 8 bytes, and its block's hash" taggedAs UnitTest in {
    val number = BigInt("0102030405060708", 16)
    Hex.toHexString(BlockDiffCodec.key(0x01, number, fill(0xab))) shouldBe "01" + "0102030405060708" + "ab" * 32
    Hex.toHexString(BlockDiffCodec.key(0x03, 0, fill(0xab))) shouldBe "03" + "00" * 8 + "ab" * 32
    Hex.toHexString(BlockDiffCodec.key(0x01, BlockDiff.MaxNumber, fill(0))) shouldBe "01" + "ff" * 8 + "00" * 32
    Hex.toHexString(BlockDiffCodec.prefix(0x01, 7)) shouldBe "01" + "0000000000000007"
    BlockDiffCodec.KeyLength shouldBe 41
    an[IllegalArgumentException] should be thrownBy BlockDiffCodec.key(0x01, BlockDiff.MaxNumber + 1, fill(1))
    an[IllegalArgumentException] should be thrownBy BlockDiffCodec.key(0x01, -1, fill(1))
    an[IllegalArgumentException] should be thrownBy BlockDiffCodec.key(0x01, 1, ByteString(1, 2, 3))
  }

  "A version 1 record" should "be refused as that, whatever key it is under" taggedAs UnitTest in {
    Seq(1 -> one, 2 -> two, 3 -> three).foreach { (n, diff) =>
      BlockDiffCodec
        .decodeUndo(undoKey(diff), vector(s"blockdiff-golden-v$n"))
        .left
        .map(_.reason) shouldBe Left(BlockDiffCodec.Rejection.UnknownVersion)
    }
  }

  "A record with no entries" should "be legal, and 144 bytes" taggedAs UnitTest in {
    val empty = BlockDiff(fill(0x99), 4, fill(0x77), fill(0x88), fill(0x88), Map.empty)
    val bytes = BlockDiffCodec.encode(empty)
    Hex.toHexString(bytes) shouldBe
      "020100" + "0000000000000004" + "99" * 32 + "77" * 32 + "88" * 32 + "88" * 32 + "00" + "a89c2ba6"
    BlockDiffCodec.decodeUndo(undoKey(empty), bytes) shouldBe Right(UndoRecord.of(empty))
  }

  "A length" should "be LEB128: one byte up to 127, two from 128, three from 16384" taggedAs UnitTest in {
    // (length of the node, the bytes of that length, the record's size, the CRC32C of the undo and of the redo record)
    Seq(
      (127, "7f", 276, "3d53ce70", "1938f990"),
      (128, "8001", 278, "513fb2ce", "ce496400"),
      (16384, "808001", 16535, "cdbe9f36", "f9c1f730")
    ).foreach { case (length, encoded, size, undoCrc, redoCrc) =>
      def of(change: Change): BlockDiff =
        BlockDiff(fill(0x12), 5, fill(0x34), fill(0x56), fill(0x78), Map(PositionKey.AccountRoot -> change))
      val undo = BlockDiffCodec.encode(of(Change(Some(fill(0xc5, length)), None)))
      val redo = BlockDiffCodec.encode(redoOf(of(Change(None, Some(fill(0xc5, length))))))
      withClue(s"a node of $length bytes: ") {
        (undo.length, redo.length) shouldBe (size, size)
        (tail(undo), tail(redo)) shouldBe (undoCrc, redoCrc)
        // header 139, count 1, tag 1, key length 1, key 1, shape or presence 1: the length starts at 144
        Seq(undo, redo).foreach(bytes =>
          Hex.toHexString(bytes.slice(144, 144 + encoded.length / 2)) shouldBe encoded
        )
      }
    }
  }

  "Records of 200 entries over both tries" should "sort them by trie and then by key, bytes compared unsigned" taggedAs
    UnitTest in {
      val changes = (0 until 100).flatMap { i =>
        val account = PositionKey(None, ByteString(0x00, i)) ->
          Change(Option.when(i % 2 != 0)(fill(i)), Some(fill(i + 1, 33)))
        val storage = PositionKey(Some(fill(i % 7 + 1)), ByteString(0x10 | (i % 16))) ->
          Change(Some(fill(i, 40)), Option.when(i % 3 != 0)(fill(i + 2, 35)))
        Seq(account, storage)
      }.toMap
      changes.size shouldBe 200
      val diff = BlockDiff(fill(0xa1), 6, fill(0xa2), fill(0xa3), fill(0xa4), changes)
      val undo = BlockDiffCodec.encode(diff)
      (undo.length, tail(undo)) shouldBe (10659, "45780711")
      BlockDiffCodec.decodeUndo(undoKey(diff), undo) shouldBe Right(UndoRecord.of(diff))
      val redo = BlockDiffCodec.encode(redoOf(diff))
      (redo.length, tail(redo)) shouldBe (10021, "ac82508f")
      BlockDiffCodec.decodeRedo(redoKey(diff), redo) shouldBe Right(redoOf(diff))
    }

  "The key of a position's row" should "be the hex-prefix path, after the owner in a storage trie" taggedAs UnitTest in {
    def hp(nibbles: Int*): String = Hex.toHexString(PositionKey.at(None, NibblePath(nibbles*)).rowKey)
    hp() shouldBe "00"
    hp(0) shouldBe "10"
    hp(0xa) shouldBe "1a"
    hp(0xa, 0xb) shouldBe "00ab"
    hp(0xa, 0xb, 0xc) shouldBe "1abc"
    PositionKey.at(None, NibblePath(Seq.fill(63)(0xf)*)).rowKey.length shouldBe 32
    PositionKey.at(None, NibblePath(Seq.fill(64)(0xf)*)).rowKey.length shouldBe 33
    Hex.toHexString(PositionKey.at(Some(fill(0xaa)), NibblePath(0xa)).rowKey) shouldBe "aa" * 32 + "1a"
  }
