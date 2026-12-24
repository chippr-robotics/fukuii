package com.chipprbots.ethereum.db.storage.pathstate

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32C

import org.apache.pekko.util.ByteString

import scala.util.Random

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.storage.pathstate.BlockDiffCodec.Rejection
import com.chipprbots.ethereum.mpt.NibblePath
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 Track C, T066: what the changeset record's reader refuses, and what it does not look at.
  *
  * The reader checks structure only (data-model 4.2): a record it accepts is well formed, and re-encodes to the bytes
  * it was read from. Whether a node is large enough to have a row, and whether a prior differs from its next, are the
  * writer's rules, held by [[BlockDiff.validate]] and not by the codec.
  *
  * The records here are put together byte by byte, with their checksum made right, so that each case shows the one
  * defect it is about and not a checksum that no longer matches.
  */
class BlockDiffCodecSpec extends AnyFlatSpec with Matchers:

  private def fill(byte: Int, length: Int = 32): Array[Byte] = Array.fill[Byte](length)(byte.toByte)
  private val hash = fill(0x11)
  private def keyFor(kind: Int, number: Int = 9, of: Array[Byte] = hash): Array[Byte] =
    bytes(kind, 0, 0, 0, 0, 0, 0, 0, number) ++ of
  private val key: Array[Byte] = keyFor(1)

  private def bytes(values: Int*): Array[Byte] = values.map(_.toByte).toArray

  /** `body` with its CRC32C behind it. */
  private def withCrc(body: Array[Byte]): Array[Byte] =
    val crc = new CRC32C
    crc.update(body, 0, body.length)
    val value = crc.getValue
    body ++ bytes((value >>> 24).toInt, (value >>> 16).toInt, (value >>> 8).toInt, value.toInt)

  /** A record made by hand: its header, then `afterHeader` (the entry count and the entries), then the checksum. */
  private def record(
      afterHeader: Array[Byte],
      version: Int = 2,
      kind: Int = 1,
      flags: Int = 0,
      blockHash: Array[Byte] = hash
  ): Array[Byte] =
    val out = new ByteArrayOutputStream
    out.write(bytes(version, kind, flags))
    out.write(bytes(0, 0, 0, 0, 0, 0, 0, 9))
    out.write(blockHash)
    out.write(fill(0x22))
    out.write(fill(0x33))
    out.write(fill(0x44))
    out.write(afterHeader)
    withCrc(out.toByteArray)

  /** One entry of the account trie at path `[a]`: a three-byte prior, no next. */
  private val entryA = bytes(0x01, 0x01, 0x1a, 0x01, 0x03, 0xc2, 0x01, 0x02)
  private val entryB = bytes(0x01, 0x01, 0x1b, 0x01, 0x03, 0xc2, 0x01, 0x02)

  private def rejectedRedo(record: Array[Byte], recordKey: Array[Byte] = keyFor(3)): Rejection =
    BlockDiffCodec.decodeRedo(recordKey, record) match
      case Left(refused) => refused.reason
      case Right(redo)   => fail(s"accepted: $redo")

  private def rejected(record: Array[Byte], recordKey: Array[Byte] = key): Rejection =
    BlockDiffCodec.decodeUndo(recordKey, record) match
      case Left(refused) => refused.reason
      case Right(diff)   => fail(s"accepted: $diff")

  "The record's reader" should "accept a well-formed record made by hand" taggedAs UnitTest in {
    val diff = BlockDiffCodec.decodeUndo(key, record(bytes(0x02) ++ entryA ++ entryB)).toOption.get
    diff.number shouldBe 9
    diff.entries.keySet shouldBe Set(PositionKey.at(None, NibblePath(0xa)), PositionKey.at(None, NibblePath(0xb)))
    diff.incomplete shouldBe false
  }

  it should "refuse a version it does not know, before anything else" taggedAs UnitTest in {
    // version 1 has no reader: no released datadir has it
    rejected(record(bytes(0x00), version = 1)) shouldBe Rejection.UnknownVersion
    rejected(record(bytes(0x00), version = 3)) shouldBe Rejection.UnknownVersion
    rejected(record(bytes(0x00), version = 0)) shouldBe Rejection.UnknownVersion
    // also when nothing after the version would make sense in this version's layout
    rejected(bytes(0x01, 0xff, 0xff)) shouldBe Rejection.UnknownVersion
    rejectedRedo(record(bytes(0x00), version = 1, kind = 3)) shouldBe Rejection.UnknownVersion
  }

  it should "refuse a kind it does not know, and a kind or a block hash that is not its key's" taggedAs UnitTest in {
    // the kind reserved for the exportable write set, under this kind's key and under its own
    rejected(record(bytes(0x00), kind = 2)) shouldBe Rejection.UnknownKind
    rejected(record(bytes(0x00), kind = 4)) shouldBe Rejection.UnknownKind
    rejected(record(bytes(0x00), kind = 2), keyFor(2)) shouldBe Rejection.KeyMismatch
    // a redo record under an undo record's key, and an undo record asked for by a redo record's
    rejected(record(bytes(0x00), kind = 3)) shouldBe Rejection.KeyMismatch
    rejected(record(bytes(0x00)), keyFor(3)) shouldBe Rejection.KeyMismatch
    rejectedRedo(record(bytes(0x00))) shouldBe Rejection.KeyMismatch
    // another block's hash, another height, a key of version 1
    rejected(record(bytes(0x00), blockHash = fill(0x12))) shouldBe Rejection.KeyMismatch
    rejected(record(bytes(0x00)), keyFor(1, number = 10)) shouldBe Rejection.KeyMismatch
    rejected(record(bytes(0x00)), hash :+ 0x01.toByte) shouldBe Rejection.KeyMismatch
    rejected(record(bytes(0x00)), hash) shouldBe Rejection.KeyMismatch
  }

  it should "refuse a flag it does not know, the reserved one included" taggedAs UnitTest in {
    Seq(0x01, 0x03, 0x04, 0x80, 0xff).foreach { flags =>
      withClue(f"flags $flags%02x: ")(rejected(record(bytes(0x00), flags = flags)) shouldBe Rejection.UnknownFlags)
    }
    BlockDiffCodec.decodeUndo(key, record(bytes(0x00), flags = 0x02)).map(_.incomplete) shouldBe Right(true)
    // a redo record is never a tombstone: one that would be too large is not written
    rejectedRedo(record(bytes(0x00), kind = 3, flags = 0x02)) shouldBe Rejection.UnknownFlags
  }

  it should "refuse a tombstone that has entries" taggedAs UnitTest in {
    rejected(record(bytes(0x01) ++ entryA, flags = 0x02)) shouldBe Rejection.TombstoneWithEntries
  }

  it should "refuse a record whose checksum does not match, wherever the damage is" taggedAs UnitTest in {
    val good = record(bytes(0x01) ++ entryA)
    Seq(3, 60, 100, 139, 141, good.length - 5, good.length - 1).foreach { at =>
      val damaged = good.clone()
      damaged(at) = (damaged(at) ^ 0x01).toByte
      withClue(s"byte $at: ")(rejected(damaged) shouldBe Rejection.BadCrc)
    }
  }

  it should "refuse a record that ends early, and one with bytes after its last entry" taggedAs UnitTest in {
    rejected(Array.emptyByteArray) shouldBe Rejection.Truncated
    rejected(bytes(0x02, 0x01, 0x00)) shouldBe Rejection.Truncated
    // the count says two entries and there is one
    rejected(record(bytes(0x02) ++ entryA)) shouldBe Rejection.Truncated
    // an entry cut inside its prior, and one cut inside the checksum of its next
    rejected(record(bytes(0x01) ++ entryA.dropRight(2))) shouldBe Rejection.Truncated
    rejected(record(bytes(0x01, 0x01, 0x01, 0x1a, 0x04, 0xaa, 0xbb, 0xcc))) shouldBe Rejection.Truncated
    // a length that reaches past the end
    rejected(record(bytes(0x01, 0x01, 0x01, 0x1a, 0x01, 0x7f, 0xc2))) shouldBe Rejection.Truncated
    rejected(record(bytes(0x01) ++ entryA ++ bytes(0x00))) shouldBe Rejection.TrailingBytes
    rejected(record(bytes(0x00) ++ entryA)) shouldBe Rejection.TrailingBytes
  }

  it should "refuse a length written in more bytes than it needs, or in more than nine" taggedAs UnitTest in {
    // the count 1 as two bytes
    rejected(record(bytes(0x81, 0x00) ++ entryA)) shouldBe Rejection.BadVarint
    // the count 0 as two bytes
    rejected(record(bytes(0x80, 0x00))) shouldBe Rejection.BadVarint
    // a key length of 1 as two bytes
    rejected(
      record(bytes(0x01, 0x01, 0x81, 0x00, 0x1a, 0x01, 0x03, 0xc2, 0x01, 0x02))
    ) shouldBe Rejection.BadVarint
    rejected(record(Array.fill[Byte](10)(0x80.toByte) ++ bytes(0x01))) shouldBe Rejection.BadVarint
  }

  it should "refuse a tag that names no trie, and a key that is no row key of its trie" taggedAs UnitTest in {
    rejected(record(bytes(0x01, 0x00, 0x01, 0x1a, 0x01, 0x01, 0xc0))) shouldBe Rejection.UnknownTag
    rejected(record(bytes(0x01, 0x03, 0x01, 0x1a, 0x01, 0x01, 0xc0))) shouldBe Rejection.UnknownTag
    // an account-trie key with no path at all
    rejected(record(bytes(0x01, 0x01, 0x00, 0x01, 0x01, 0xc0))) shouldBe Rejection.BadKey
    // a storage-trie key that is only an owner
    rejected(record(bytes(0x01, 0x02, 0x20) ++ fill(0xaa) ++ bytes(0x01, 0x01, 0xc0))) shouldBe Rejection.BadKey
    // paths that are not hex-prefix paths of a branch or an extension: a leaf's flag, and a padded odd nibble
    Seq(0x20, 0x3a, 0x05, 0xff).foreach { first =>
      withClue(f"a path beginning $first%02x: ") {
        rejected(record(bytes(0x01, 0x01, 0x01, first, 0x01, 0x01, 0xc0))) shouldBe Rejection.BadKey
      }
    }
  }

  it should "refuse a shape it does not know, the reserved form of a prior, and an entry with neither side" taggedAs
    UnitTest in {
      val rest = bytes(0x01, 0xc0, 0x00, 0x00, 0x00, 0x00)
      // 2 is reserved for a delta, with a next and without; 3 is nothing; 8 and up are bits this build does not know
      Seq(0x02, 0x06, 0x03, 0x07, 0x08, 0x09, 0x0d, 0x10, 0x81, 0xff).foreach { shape =>
        withClue(f"shape $shape%02x: ") {
          rejected(record(bytes(0x01, 0x01, 0x01, 0x1a, shape) ++ rest)) shouldBe Rejection.BadShape
        }
      }
      rejected(record(bytes(0x01, 0x01, 0x01, 0x1a, 0x00))) shouldBe Rejection.BothAbsent
    }

  it should "read the three shapes there are, and a next that is present as its checksum alone" taggedAs UnitTest in {
    val position = PositionKey.at(None, NibblePath(0xa))
    def entry(after: Int*): Undo =
      BlockDiffCodec
        .decodeUndo(key, record(bytes(0x01, 0x01, 0x01, 0x1a) ++ bytes(after*)))
        .toOption
        .get
        .entries(position)
    val node = ByteString(0xc2, 0x01, 0x02)
    val crc = 0x91d0ee6d
    entry(0x01, 0x03, 0xc2, 0x01, 0x02) shouldBe Undo(Some(node), None)
    entry(0x04, 0x91, 0xd0, 0xee, 0x6d) shouldBe Undo(None, Some(crc))
    entry(0x05, 0x03, 0xc2, 0x01, 0x02, 0x91, 0xd0, 0xee, 0x6d) shouldBe Undo(Some(node), Some(crc))
    // what the block left: that node, and nothing else; or no row, and no node
    Undo(None, Some(crc)).left(Some(node)) shouldBe true
    Undo(None, Some(crc)).left(Some(ByteString(0xc2, 0x01, 0x03))) shouldBe false
    Undo(None, Some(crc)).left(None) shouldBe false
    Undo(Some(node), None).left(None) shouldBe true
    Undo(Some(node), None).left(Some(node)) shouldBe false
  }

  "The redo record's reader" should "refuse a presence byte that is neither 0 nor 1, and hold everything else as the undo record's does" taggedAs
    UnitTest in {
      def redo(afterHeader: Array[Byte]): Array[Byte] = record(afterHeader, kind = 3)
      Seq(0x02, 0x04, 0xff).foreach { present =>
        rejectedRedo(redo(bytes(0x01, 0x01, 0x01, 0x1a, present, 0x01, 0xc0))) shouldBe Rejection.BadPresence
      }
      // no next: the block deleted the row
      BlockDiffCodec.decodeRedo(keyFor(3), redo(bytes(0x01, 0x01, 0x01, 0x1a, 0x00))).map(_.nexts) shouldBe
        Right(Map(PositionKey.at(None, NibblePath(0xa)) -> None))
      rejectedRedo(redo(bytes(0x02) ++ entryB ++ entryA)) shouldBe Rejection.Unsorted
      rejectedRedo(redo(bytes(0x02) ++ entryA ++ entryA)) shouldBe Rejection.Duplicate
      rejectedRedo(redo(bytes(0x01) ++ entryA ++ bytes(0x00))) shouldBe Rejection.TrailingBytes
      val damaged = redo(bytes(0x01) ++ entryA)
      damaged(145) = (damaged(145) ^ 0x01).toByte
      rejectedRedo(damaged) shouldBe Rejection.BadCrc
      rejectedRedo(redo(bytes(0x01) ++ entryA), keyFor(3, number = 8)) shouldBe Rejection.KeyMismatch
    }

  "An undo record" should "have no way to be taken for a diff that deletes what the block left" taggedAs UnitTest in {
    assertDoesNotCompile("""val diff: BlockDiff = BlockDiffCodec.decodeUndo(key, Array.emptyByteArray).toOption.get""")
    assertDoesNotCompile("""Undo(None, Some(1)).next""")
    assertCompiles("""val undo: UndoRecord = BlockDiffCodec.decodeUndo(key, Array.emptyByteArray).toOption.get""")
  }

  "The undo record's reader" should "refuse entries out of order, and a key that appears twice" taggedAs UnitTest in {
    rejected(record(bytes(0x02) ++ entryB ++ entryA)) shouldBe Rejection.Unsorted
    rejected(record(bytes(0x02) ++ entryA ++ entryA)) shouldBe Rejection.Duplicate
    // a storage-trie entry before an account-trie entry
    val inStorage = bytes(0x02, 0x21) ++ fill(0x01) ++ bytes(0x1a, 0x01, 0x01, 0xc0)
    rejected(record(bytes(0x02) ++ inStorage ++ entryA)) shouldBe Rejection.Unsorted
    BlockDiffCodec.decodeUndo(key, record(bytes(0x02) ++ entryA ++ inStorage)).map(_.entries.size) shouldBe Right(2)
    // keys compare unsigned: 0x80.. sorts after 0x7f.., and a key sorts after its own prefix
    def at(path: Int*): Array[Byte] = bytes(0x01, path.length) ++ bytes(path*) ++ bytes(0x01, 0x01, 0xc0)
    BlockDiffCodec.decodeUndo(key, record(bytes(0x02) ++ at(0x00, 0x7f) ++ at(0x00, 0x80))).isRight shouldBe true
    rejected(record(bytes(0x02) ++ at(0x00, 0x80) ++ at(0x00, 0x7f))) shouldBe Rejection.Unsorted
    BlockDiffCodec.decodeUndo(key, record(bytes(0x02) ++ at(0x00) ++ at(0x00, 0x01))).isRight shouldBe true
    rejected(record(bytes(0x02) ++ at(0x00, 0x01) ++ at(0x00))) shouldBe Rejection.Unsorted
  }

  it should "not look at the writer's rules: a node too small to be stored, a prior equal to its next" taggedAs
    UnitTest in {
      // a two-byte prior at a path that is not a root: no writer may produce it, and the reader takes it
      BlockDiffCodec
        .decodeUndo(key, record(bytes(0x01, 0x01, 0x01, 0x1a, 0x01, 0x02, 0xc1, 0x80)))
        .isRight shouldBe true

      val same = ByteString(fill(0xc5, 40))
      val noop = BlockDiff(
        ByteString(hash),
        9,
        ByteString(fill(0x22)),
        ByteString(fill(0x33)),
        ByteString(fill(0x44)),
        Map(PositionKey.at(None, NibblePath(0xa)) -> Change(Some(same), Some(same)))
      )
      BlockDiffCodec.decodeUndo(key, BlockDiffCodec.encode(noop)) shouldBe Right(UndoRecord.of(noop))
      noop.validate should contain("the account trie at [a]: prior equals next")
    }

  "The record's writer" should "refuse a diff that has no structure to write" taggedAs UnitTest in {
    val good = BlockDiff(
      ByteString(hash),
      9,
      ByteString(fill(0x22)),
      ByteString(fill(0x33)),
      ByteString(fill(0x44)),
      Map(PositionKey.AccountRoot -> Change(None, Some(ByteString(0xc0))))
    )
    BlockDiffCodec.encode(good).length should be > 144
    an[IllegalArgumentException] should be thrownBy BlockDiffCodec.encode(good.copy(blockHash = ByteString(1, 2, 3)))
    an[IllegalArgumentException] should be thrownBy BlockDiffCodec.encode(good.copy(postStateRoot = ByteString.empty))
    an[IllegalArgumentException] should be thrownBy BlockDiffCodec.encode(good.copy(number = -1))
    an[IllegalArgumentException] should be thrownBy BlockDiffCodec.encode(good.copy(number = BigInt(1) << 64))
    an[IllegalArgumentException] should be thrownBy BlockDiffCodec.encode(good.copy(incomplete = true))
    an[IllegalArgumentException] should be thrownBy BlockDiffCodec.encode(
      good.copy(changes = Map(PositionKey.AccountRoot -> Change(None, None)))
    )
    // the largest number the record holds
    val last = good.copy(number = BlockDiff.MaxNumber)
    BlockDiffCodec.decodeUndo(
      BlockDiffCodec.key(0x01, last.number, last.blockHash),
      BlockDiffCodec.encode(last)
    ) shouldBe
      Right(UndoRecord.of(last))
  }

  "Any diff a writer may produce" should "be read back as it was written, and written again to the same bytes" taggedAs
    UnitTest in {
      val random = new Random(18)
      def node(): ByteString = ByteString(Array.fill[Byte](32 + random.nextInt(500))(random.nextInt(256).toByte))
      def position(): PositionKey =
        val path = NibblePath.fromNibbles(Array.fill[Byte](random.nextInt(65))(random.nextInt(16).toByte))
        PositionKey.at(Option.when(random.nextBoolean())(ByteString(fill(random.nextInt(4)))), path)
      (1 to 200).foreach { round =>
        // The account trie's root changes with the state root: its two nodes are what the two roots are the hashes of.
        val (rootBefore, rootAfter) = (node(), node())
        val changes = Seq
          .fill(random.nextInt(60))(position())
          .distinct
          .filterNot(_ == PositionKey.AccountRoot)
          .map { p =>
            p -> (random.nextInt(3) match
              case 0 => Change(None, Some(node()))
              case 1 => Change(Some(node()), None)
              case _ => Change(Some(node()), Some(node()))
            )
          }
          .toMap + (PositionKey.AccountRoot -> Change(Some(rootBefore), Some(rootAfter)))
        val diff = BlockDiff(
          ByteString(fill(round)),
          BigInt(random.nextLong() & Long.MaxValue),
          ByteString(fill(round + 1)),
          ByteString(kec256(rootBefore.toArray)),
          ByteString(kec256(rootAfter.toArray)),
          changes
        )
        withClue(s"round $round: ") {
          diff.validate shouldBe empty
          val encoded = BlockDiffCodec.encode(diff)
          val decoded = BlockDiffCodec.decodeUndo(BlockDiffCodec.key(0x01, diff.number, diff.blockHash), encoded)
          decoded shouldBe Right(UndoRecord.of(diff))
          // with the rows the block left, the whole diff again
          decoded.toOption.get.diffOver(position => diff.changes(position).next) shouldBe diff
          ByteString(BlockDiffCodec.encode(decoded.toOption.get)) shouldBe ByteString(encoded)
          diff.byHash.size shouldBe diff.changes.values.flatMap(_.next).toSet.size
          // the length a writer holds against its bound, without making the bytes
          BlockDiffCodec.encodedLength(diff) shouldBe encoded.length
          val undo = UndoRecord.of(diff)
          val redo = RedoRecord(
            undo.blockHash,
            undo.number,
            undo.parentHash,
            undo.preStateRoot,
            undo.postStateRoot,
            diff.changes.view.mapValues(_.next).toMap
          )
          val encodedRedo = BlockDiffCodec.encode(redo)
          BlockDiffCodec
            .decodeRedo(BlockDiffCodec.key(0x03, diff.number, diff.blockHash), encodedRedo) shouldBe Right(redo)
          redo.header shouldBe undo.header
          // the bound is on both sides together, so neither record of a block within it is above it
          BlockDiffCodec.boundedLength(diff) should be >= encodedRedo.length.toLong
          // the envelope and the keys once, the checksums not at all
          val envelope = BlockDiffCodec.encodedLength(diff.copy(changes = Map.empty))
          val keys = diff.changes.keysIterator.map(position => 2 + position.rowKey.length).sum
          BlockDiffCodec.boundedLength(diff) shouldBe
            encoded.length + encodedRedo.length - envelope - keys - 4 * diff.changes.values.count(_.next.isDefined)
        }
      }
    }

  "The length of a record" should "be known without writing it, for lengths of one, two and three bytes" taggedAs
    UnitTest in {
      def sized(nodeLength: Int, entries: Int): BlockDiff =
        val root = ByteString(fill(0xa0, nodeLength))
        BlockDiff(
          ByteString(hash),
          9,
          ByteString(fill(0x22)),
          BlockDiff.EmptyRoot,
          ByteString(kec256(root.toArray)),
          (1 to entries)
            .map(i =>
              PositionKey
                .at(None, NibblePath.fromNibbles(Array((i / 16).toByte, (i % 16).toByte))) -> Change(Some(root), None)
            )
            .toMap + (PositionKey.AccountRoot -> Change(None, Some(root)))
        )
      for
        nodeLength <- Seq(32, 127, 128, 16383, 16384, 70000)
        entries <- Seq(0, 1, 126, 127, 128, 200)
      do
        val diff = sized(nodeLength, entries)
        withClue(s"nodes of $nodeLength bytes, $entries entries: ") {
          BlockDiffCodec.encodedLength(diff) shouldBe BlockDiffCodec.encode(diff).length
        }
      val tombstone = sized(32, 0).copy(changes = Map.empty, incomplete = true)
      BlockDiffCodec.encodedLength(tombstone) shouldBe BlockDiffCodec.encode(tombstone).length
    }

  private val big = ByteString(fill(0xc5, 32))
  private val small = ByteString(fill(0xc5, 31))
  private val below = PositionKey.at(None, NibblePath(1))
  private def rootHash(node: Option[ByteString]): ByteString =
    node.fold(BlockDiff.EmptyRoot)(n => ByteString(kec256(n.toArray)))

  /** A diff whose account-trie root goes from `before` to `after`, with the state roots that go with them. */
  private def moving(before: Option[ByteString], after: Option[ByteString])(others: (PositionKey, Change)*): BlockDiff =
    BlockDiff(
      ByteString(hash),
      9,
      ByteString(fill(0x22)),
      rootHash(before),
      rootHash(after),
      others.toMap + (PositionKey.AccountRoot -> Change(before, after))
    )

  private val oldRoot = Some(ByteString(fill(0xa0, 80)))
  private val newRoot = Some(ByteString(fill(0xb0, 80)))

  "A diff's own check" should "pass what a writer produces" taggedAs UnitTest in {
    moving(oldRoot, newRoot)().validate shouldBe empty
    moving(oldRoot, newRoot)(below -> Change(None, Some(big))).validate shouldBe empty
    // a root is stored at any size, in the account trie and in a storage trie
    moving(Some(small), Some(ByteString(0xc0)))().validate shouldBe empty
    moving(oldRoot, newRoot)(
      PositionKey.at(Some(ByteString(fill(7))), NibblePath.Empty) -> Change(None, Some(small))
    ).validate shouldBe empty
    // a state that was empty, and one that becomes empty: an empty trie has no root row
    moving(None, newRoot)().validate shouldBe empty
    moving(oldRoot, None)().validate shouldBe empty
    // a block that changes no stored node
    moving(oldRoot, newRoot)().copy(postStateRoot = rootHash(oldRoot), changes = Map.empty).validate shouldBe empty
    // a tombstone says nothing of the root
    moving(oldRoot, newRoot)().copy(changes = Map.empty, incomplete = true).validate shouldBe empty
  }

  it should "name a node too small to be stored, an entry that says nothing, and a tombstone with entries" taggedAs
    UnitTest in {
      moving(oldRoot, newRoot)(below -> Change(None, Some(small))).validate shouldBe
        Seq("the account trie at [1]: the next is not a stored node")
      moving(oldRoot, newRoot)(below -> Change(Some(small), None)).validate shouldBe
        Seq("the account trie at [1]: the prior is not a stored node")
      moving(oldRoot, newRoot)(below -> Change(Some(big), Some(big))).validate shouldBe
        Seq("the account trie at [1]: prior equals next")
      moving(oldRoot, newRoot)(below -> Change(None, None)).validate shouldBe
        Seq("the account trie at [1]: neither a prior nor a next")
      moving(oldRoot, newRoot)().copy(incomplete = true).validate shouldBe Seq("a tombstone has entries")
      moving(oldRoot, newRoot)().copy(parentHash = ByteString(1)).validate shouldBe
        Seq("a block hash or state root is not 32 bytes")
    }

  it should "hold the account trie's root to the two state roots" taggedAs UnitTest in {
    // the state root changes and nothing is said of the root row
    moving(oldRoot, newRoot)().copy(changes = Map(below -> Change(None, Some(big)))).validate shouldBe
      Seq("the state root changes and the account trie's root has no entry")
    // the root row is not the node either state root names: a diff built from another world of the block
    moving(oldRoot, newRoot)().copy(preStateRoot = ByteString(fill(0x33))).validate shouldBe
      Seq("the prior of the account trie's root is not the pre-state root")
    moving(oldRoot, newRoot)().copy(postStateRoot = ByteString(fill(0x44))).validate shouldBe
      Seq("the next of the account trie's root is not the post-state root")
    // a root entry where the state root does not change
    moving(oldRoot, newRoot)().copy(postStateRoot = rootHash(oldRoot)).validate should contain(
      "the state root does not change and the account trie's root has an entry"
    )
    // a prior claimed for a state that was empty
    moving(oldRoot, newRoot)().copy(preStateRoot = BlockDiff.EmptyRoot).validate shouldBe
      Seq("the prior of the account trie's root is not the pre-state root")
  }
