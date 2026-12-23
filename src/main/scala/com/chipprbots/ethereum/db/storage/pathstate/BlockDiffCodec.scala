package com.chipprbots.ethereum.db.storage.pathstate

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.zip.CRC32C

import org.apache.pekko.util.ByteString

/** What a block's undo record says of one position: what it held before the block, and the CRC32C of what the block left
  * there. The node the block left is '''not here''': `nextCrc` is `None` when the block left no row, and is never a reason to
  * write one or to delete one going forward. That is a [[RedoRecord]]'s to say.
  */
final case class Undo(prior: Option[ByteString], nextCrc: Option[Int]):
  /** Whether `row` is what the block left. A CRC, against damage and not against design: the state root is what says a
    * state is a block's.
    */
  def left(row: Option[ByteString]): Boolean = row.map(BlockDiffCodec.crc32c) == nextCrc

/** Kind 1: what reversing a block needs (spec 018 data-model 4.2). Its own type and not a [[BlockDiff]]: read as one, a
  * position whose next is not recorded would be a deletion.
  */
final case class UndoRecord(
    blockHash: ByteString,
    number: BigInt,
    parentHash: ByteString,
    preStateRoot: ByteString,
    postStateRoot: ByteString,
    entries: Map[PositionKey, Undo],
    incomplete: Boolean = false
):
  def header: BlockDiffCodec.Header =
    BlockDiffCodec.Header(blockHash, number, parentHash, preStateRoot, postStateRoot, incomplete, entries.size.toLong)

object UndoRecord:
  def of(diff: BlockDiff): UndoRecord =
    UndoRecord(
      diff.blockHash,
      diff.number,
      diff.parentHash,
      diff.preStateRoot,
      diff.postStateRoot,
      diff.changes.view.mapValues(change => Undo(change.prior, change.next.map(BlockDiffCodec.crc32c))).toMap,
      diff.incomplete
    )

/** Kind 3: what the block left at each position of its undo record (`None`: no row), written when the block is
  * reversed, so that it can be applied again without being executed.
  */
final case class RedoRecord(
    blockHash: ByteString,
    number: BigInt,
    parentHash: ByteString,
    preStateRoot: ByteString,
    postStateRoot: ByteString,
    nexts: Map[PositionKey, Option[ByteString]]
):
  def header: BlockDiffCodec.Header =
    BlockDiffCodec.Header(
      blockHash,
      number,
      parentHash,
      preStateRoot,
      postStateRoot,
      incomplete = false,
      nexts.size.toLong
    )

/** The records of CF `v` (spec 018 data-model 4.2), version 2. '''The layout is frozen''': golden vectors pin it byte for
  * byte, and any change to it raises the database's format number ([[com.chipprbots.ethereum.db.storage.DatabaseFormat]],
  * data-model 4.4). Version 1 was never released and is refused.
  *
  * {{{
  * key:    kind(1) | blockNumber(8) | blockHash(32)
  * record: version(1) = 02 | kind(1) | flags(1) | blockNumber(8) | blockHash(32) | parentHash(32)
  *           | preStateRoot(32) | postStateRoot(32) | entryCount(uvarint) | entries | crc32c(4)
  * entry of kind 1 (undo): tag(1) | keyLength(uvarint) | key | shape(1) | [length(uvarint) | prior] | [crc32c(next)(4)]
  * entry of kind 3 (redo): tag(1) | keyLength(uvarint) | key | present(1) | [length(uvarint) | next]
  * shape: bits 0-1: 0 no prior, 1 the prior in full, 2 reserved (a delta); bit 2: there is a next, whose CRC follows
  * }}}
  *
  * Integers are big-endian. `uvarint` is LEB128 in at most 9 bytes. `tag` is 1 for the account trie and 2 for a storage
  * trie, and `key` is the row's key in its column family (`HP(path)`, after the 32-byte owner for a storage trie), so
  * that applying an entry is one put or one delete with nothing encoded again. Entries are sorted by `(tag, key)`,
  * bytes compared unsigned, and unique. The CRC is CRC32C (Castagnoli) of every byte before it. The number comes first
  * in the key after the kind, so the records of a range of heights are one range of keys.
  *
  * The codec checks '''structure only''': what it rejects is listed in [[BlockDiffCodec.Rejection]]. It does not ask whether
  * a node is large enough to be stored or whether a prior differs from its next: those are the writer's rules
  * ([[BlockDiff.validate]]). What it accepts it re-encodes to the same bytes, which is why a length written in more
  * bytes than it needs is refused.
  */
object BlockDiffCodec:

  val Version: Byte = 0x02

  /** The local part of a block's record: the undo of its trie nodes. Kind 2 is reserved for the exportable write set
    * (spec 025) under its own key, and is not written.
    */
  val UndoKind: Byte = 0x01

  /** What a reversed block left, so that it can be applied again. */
  val RedoKind: Byte = 0x03

  /** Reserved (entries compressed): a record with it set is refused. */
  val FlagCompressed: Int = 0x01

  /** The record is a tombstone: it has no entries, and no move may cross it. */
  val FlagIncomplete: Int = 0x02

  val TagAccountTrie: Byte = 0x01
  val TagStorageTrie: Byte = 0x02

  private val PriorAbsent = 0
  private val PriorInFull = 1
  private val PriorMask = 0x03
  private val NextPresent = 0x04

  private val HashLength = BlockDiff.HashLength

  /** A record's key: its kind, its block's number and hash. */
  val KeyLength: Int = 1 + 8 + HashLength
  private val HeaderLength = 3 + 8 + 4 * HashLength
  private val CrcLength = 4
  private val MaxVarintBytes = 9

  /** Why a record was refused. */
  enum Rejection:
    case UnknownVersion, UnknownKind, UnknownFlags

    /** The record's kind, number or block hash is not the one its key names: a key and value were mixed up. */
    case KeyMismatch
    case Truncated, TrailingBytes, BadCrc

    /** A length written in more bytes than it needs, or in more than nine. */
    case BadVarint
    case UnknownTag

    /** A key that is no row key of its column family: not a hex-prefix path, or too short to hold an owner. */
    case BadKey
    case BadPresence

    /** An undo entry's shape has a bit this build does not know, or the reserved form of a prior. */
    case BadShape
    case BothAbsent
    case Unsorted, Duplicate, TombstoneWithEntries

  final case class Rejected(reason: Rejection, detail: String)

  /** The key of the record of `kind` of a block in CF `v`. */
  def key(kind: Byte, number: BigInt, blockHash: ByteString): Array[Byte] =
    require(blockHash.length == HashLength, "a block hash is 32 bytes")
    prefix(kind, number) ++ blockHash.toArray

  /** What the keys of the records of `kind` at height `number` begin with, and the first key any of them could have. */
  def prefix(kind: Byte, number: BigInt): Array[Byte] =
    require(number >= 0 && number <= BlockDiff.MaxNumber, s"block number $number does not fit 8 bytes")
    ByteBuffer.allocate(9).put(kind).putLong(number.toLong).array()

  def crc32c(bytes: Array[Byte], offset: Int, length: Int): Int =
    val crc = new CRC32C
    crc.update(bytes, offset, length)
    crc.getValue.toInt

  def crc32c(node: ByteString): Int = crc32c(node.toArray, 0, node.length)

  /** The undo record of `diff`. A diff with no structure to write (a hash that is not 32 bytes, a number past 8 bytes, a
    * tombstone with entries, an entry with neither side) is a bug in its writer and throws.
    */
  def encode(diff: BlockDiff): Array[Byte] = encode(UndoRecord.of(diff))

  def encode(undo: UndoRecord): Array[Byte] =
    require(!undo.incomplete || undo.entries.isEmpty, "a tombstone has no entries")
    encoded(UndoKind, undo.header, undo.entries) { (out, position, entry) =>
      require(entry.prior.isDefined || entry.nextCrc.isDefined, s"${position.show}: neither a prior nor a next")
      out.write((if entry.prior.isDefined then PriorInFull else PriorAbsent) | entry.nextCrc.fold(0)(_ => NextPresent))
      entry.prior.foreach(writeNode(out, _))
      entry.nextCrc.foreach(writeInt(out, _))
    }

  def encode(redo: RedoRecord): Array[Byte] =
    encoded(RedoKind, redo.header, redo.nexts) { (out, _, next) =>
      out.write(if next.isDefined then 1 else 0)
      next.foreach(writeNode(out, _))
    }

  private def encoded[A](kind: Byte, of: Header, entries: Map[PositionKey, A])(
      write: (ByteArrayOutputStream, PositionKey, A) => Unit
  ): Array[Byte] =
    require(
      Seq(of.blockHash, of.parentHash, of.preStateRoot, of.postStateRoot).forall(_.length == HashLength),
      "a block hash or state root is not 32 bytes"
    )
    require(of.number >= 0 && of.number <= BlockDiff.MaxNumber, s"block number ${of.number} does not fit 8 bytes")

    val out = new ByteArrayOutputStream(HeaderLength + 16 + entries.size * 96)
    out.write(Version)
    out.write(kind)
    out.write(if of.incomplete then FlagIncomplete else 0)
    writeLong(out, of.number.toLong)
    Seq(of.blockHash, of.parentHash, of.preStateRoot, of.postStateRoot).foreach(hash => out.write(hash.toArray))

    val sorted = entries.toSeq
      .map((position, entry) =>
        (if position.owner.isEmpty then TagAccountTrie else TagStorageTrie, position.rowKey, entry, position)
      )
      .sortWith { case ((tagA, keyA, _, _), (tagB, keyB, _, _)) =>
        tagA < tagB || (tagA == tagB && Arrays.compareUnsigned(keyA, keyB) < 0)
      }
    writeVarint(out, sorted.size.toLong)
    sorted.foreach { case (tag, key, entry, position) =>
      out.write(tag)
      writeVarint(out, key.length.toLong)
      out.write(key)
      write(out, position, entry)
    }
    val body = out.toByteArray
    writeInt(out, crc32c(body, 0, body.length))
    out.toByteArray

  /** How many bytes [[encode]] makes of `diff`, without making them. */
  def encodedLength(diff: BlockDiff): Long =
    lengthWith(diff)(change => 1L + change.prior.fold(0L)(nodeLength) + change.next.fold(0L)(_ => CrcLength.toLong))

  /** What a writer holds against its bound on a record's size before it decides to write one at all: the priors '''and the
    * nexts''', though an undo record holds no next. A block whose changes are beyond the bound is a tombstone whichever of
    * the two sides makes it so, and a redo record is then never beyond a bound its undo was within.
    */
  def boundedLength(diff: BlockDiff): Long =
    lengthWith(diff)(change => 2L + change.prior.fold(0L)(nodeLength) + change.next.fold(0L)(nodeLength))

  private def lengthWith(diff: BlockDiff)(of: Change => Long): Long =
    diff.changes.foldLeft(HeaderLength.toLong + varintLength(diff.changes.size.toLong) + CrcLength) {
      case (total, (position, change)) =>
        val keyLength = position.owner.fold(0)(_.length) + position.hp.length
        total + 1 + varintLength(keyLength.toLong) + keyLength + of(change)
    }

  private def nodeLength(node: ByteString): Long = varintLength(node.length.toLong).toLong + node.length

  private def varintLength(value: Long): Int =
    var rest = value
    var bytes = 1
    while (rest & ~0x7fL) != 0 do
      bytes += 1
      rest >>>= 7
    bytes

  private def writeLong(out: ByteArrayOutputStream, value: Long): Unit =
    var shift = 56
    while shift >= 0 do
      out.write((value >>> shift).toInt & 0xff)
      shift -= 8

  private def writeVarint(out: ByteArrayOutputStream, value: Long): Unit =
    var rest = value
    while (rest & ~0x7fL) != 0 do
      out.write(((rest & 0x7f) | 0x80).toInt)
      rest >>>= 7
    out.write(rest.toInt)

  private def writeInt(out: ByteArrayOutputStream, value: Int): Unit =
    out.write(value >>> 24)
    out.write(value >>> 16)
    out.write(value >>> 8)
    out.write(value)

  private def writeNode(out: ByteArrayOutputStream, node: ByteString): Unit =
    writeVarint(out, node.length.toLong)
    out.write(node.toArray)

  /** The undo record stored under `key`, or why it is refused. */
  def decodeUndo(key: Array[Byte], record: Array[Byte]): Either[Rejected, UndoRecord] =
    refusing(new Reader(UndoKind, key, record).undo())

  /** The redo record stored under `key`, or why it is refused. */
  def decodeRedo(key: Array[Byte], record: Array[Byte]): Either[Rejected, RedoRecord] =
    refusing(new Reader(RedoKind, key, record).redo())

  /** What a record says of its block before its entries: the block, its parent, the two state roots, whether it is a
    * tombstone, and how many entries follow. The record is held to its key and its checksum as [[decodeUndo]] holds it;
    * the entries are not parsed.
    */
  final case class Header(
      blockHash: ByteString,
      number: BigInt,
      parentHash: ByteString,
      preStateRoot: ByteString,
      postStateRoot: ByteString,
      incomplete: Boolean,
      entries: Long
  )

  /** The header of the record of `kind` stored under `key`. */
  def decodeHeader(kind: Byte, key: Array[Byte], record: Array[Byte]): Either[Rejected, Header] =
    refusing(new Reader(kind, key, record).header())

  private def refusing[A](read: => A): Either[Rejected, A] =
    try Right(read)
    catch case Refuse(rejected) => Left(rejected)

  final private case class Refuse(rejected: Rejected) extends RuntimeException(null, null, false, false)

  private def refuse(reason: Rejection, detail: String): Nothing = throw Refuse(Rejected(reason, detail))

  final private class Reader(kind: Byte, key: Array[Byte], record: Array[Byte]):
    private val end = record.length - CrcLength
    private var at = 0

    def undo(): UndoRecord =
      val of = header()
      val read = entries(of) { index =>
        val shape = take(1, "an entry's shape")(0) & 0xff
        val priorForm = shape & PriorMask
        if (shape & ~(PriorMask | NextPresent)) != 0 || priorForm > PriorInFull then
          refuse(Rejection.BadShape, f"shape $shape%02x")
        if shape == PriorAbsent then refuse(Rejection.BothAbsent, s"entry $index has neither a prior nor a next")
        val prior = Option.when(priorForm == PriorInFull)(node("a prior"))
        val nextCrc = Option.when((shape & NextPresent) != 0)(int(take(CrcLength, "the checksum of a next"), 0))
        Undo(prior, nextCrc)
      }
      UndoRecord(of.blockHash, of.number, of.parentHash, of.preStateRoot, of.postStateRoot, read, of.incomplete)

    def redo(): RedoRecord =
      val of = header()
      val read = entries(of) { _ =>
        take(1, "a next's presence")(0) match
          case 0     => None
          case 1     => Some(node("a next"))
          case other => refuse(Rejection.BadPresence, s"presence ${other & 0xff} for a next")
      }
      RedoRecord(of.blockHash, of.number, of.parentHash, of.preStateRoot, of.postStateRoot, read)

    def header(): Header =
      if key.length != KeyLength then
        refuse(Rejection.KeyMismatch, s"a record key is $KeyLength bytes, not ${key.length}")
      if key(0) != kind then refuse(Rejection.KeyMismatch, s"a key of kind ${key(0) & 0xff}, not $kind")
      if record.isEmpty then refuse(Rejection.Truncated, "an empty record")
      // The version comes first, alone: another version may lay out everything after it differently.
      if record(0) != Version then refuse(Rejection.UnknownVersion, s"version ${record(0) & 0xff}")
      if record.length < HeaderLength + 1 + CrcLength then
        refuse(Rejection.Truncated, s"${record.length} bytes cannot hold a record")
      if record(1) != UndoKind && record(1) != RedoKind then
        refuse(Rejection.UnknownKind, s"kind ${record(1) & 0xff}")
      if record(1) != kind then
        refuse(Rejection.KeyMismatch, s"kind ${record(1) & 0xff} under a key of kind ${kind & 0xff}")
      val flags = record(2) & 0xff
      if (flags & ~FlagIncomplete) != 0 || (kind == RedoKind && flags != 0) then
        refuse(Rejection.UnknownFlags, f"flags $flags%02x")

      val stored = int(record, end)
      val computed = crc32c(record, 0, end)
      if stored != computed then refuse(Rejection.BadCrc, f"crc32c $stored%08x, computed $computed%08x")

      at = 3
      if !Arrays.equals(record, at, at + 8, key, 1, 9) then
        refuse(Rejection.KeyMismatch, "the record's block number is not its key's")
      val number = BigInt(1, take(8, "the block number"))
      val blockHash = ByteString(take(HashLength, "the block hash"))
      if !Arrays.equals(blockHash.toArray, 0, HashLength, key, 9, KeyLength) then
        refuse(Rejection.KeyMismatch, "the record's block hash is not its key's")
      val parentHash = ByteString(take(HashLength, "the parent hash"))
      val preStateRoot = ByteString(take(HashLength, "the pre-state root"))
      val postStateRoot = ByteString(take(HashLength, "the post-state root"))
      val incomplete = (flags & FlagIncomplete) != 0
      val count = varint("the entry count")
      if incomplete && count != 0 then refuse(Rejection.TombstoneWithEntries, s"a tombstone with $count entries")
      Header(blockHash, number, parentHash, preStateRoot, postStateRoot, incomplete, count)

    private def entries[A](of: Header)(value: Long => A): Map[PositionKey, A] =
      val found = Map.newBuilder[PositionKey, A]
      var previousTag: Byte = 0
      var previousKey: Array[Byte] = Array.emptyByteArray
      var read = 0L
      while read < of.entries do
        val tag = take(1, "an entry's tag")(0)
        if tag != TagAccountTrie && tag != TagStorageTrie then refuse(Rejection.UnknownTag, s"tag ${tag & 0xff}")
        val entryKey = take(length("a key"), "a key")
        if read > 0 then
          val order =
            if tag != previousTag then java.lang.Byte.compare(tag, previousTag)
            else Arrays.compareUnsigned(entryKey, previousKey)
          if order == 0 then refuse(Rejection.Duplicate, s"entry $read repeats the key before it")
          if order < 0 then refuse(Rejection.Unsorted, s"entry $read sorts before the one before it")
        val position = positionOf(tag, entryKey)
        found += position -> value(read)
        previousTag = tag
        previousKey = entryKey
        read += 1

      if at != end then refuse(Rejection.TrailingBytes, s"${end - at} bytes after the last entry")
      found.result()

    private def int(bytes: Array[Byte], from: Int): Int = ByteBuffer.wrap(bytes, from, CrcLength).getInt

    private def take(length: Int, what: String): Array[Byte] =
      if length < 0 || length > end - at then refuse(Rejection.Truncated, s"the record ends inside $what")
      val bytes = Arrays.copyOfRange(record, at, at + length)
      at += length
      bytes

    /** LEB128, at most nine bytes, and in as few bytes as the value needs. */
    private def varint(what: String): Long =
      var value = 0L
      var shift = 0
      var bytes = 0
      var more = true
      while more do
        if at >= end then refuse(Rejection.Truncated, s"the record ends inside $what")
        if bytes == MaxVarintBytes then refuse(Rejection.BadVarint, s"$what is longer than $MaxVarintBytes bytes")
        val b = record(at) & 0xff
        at += 1
        bytes += 1
        value |= (b & 0x7fL) << shift
        shift += 7
        more = (b & 0x80) != 0
        if !more && b == 0 && bytes > 1 then
          refuse(Rejection.BadVarint, s"$what is written in more bytes than it needs")
      value

    private def length(what: String): Int =
      val value = varint(s"the length of $what")
      if value > end - at then refuse(Rejection.Truncated, s"the record ends inside $what")
      value.toInt

    private def node(what: String): ByteString = ByteString(take(length(what), what))

    private def positionOf(tag: Byte, entryKey: Array[Byte]): PositionKey =
      val ownerLength = if tag == TagStorageTrie then PositionKey.OwnerLength else 0
      if entryKey.length <= ownerLength then
        refuse(Rejection.BadKey, s"a key of ${entryKey.length} bytes holds no path for tag ${tag & 0xff}")
      // A hex-prefix path that is not a leaf's: its first nibble is 0 (even length, then a zero nibble) or 1 (odd).
      val first = entryKey(ownerLength) & 0xff
      if (first >> 4) > 1 || ((first >> 4) == 0 && (first & 0x0f) != 0) then
        refuse(Rejection.BadKey, f"a path that begins $first%02x is not a hex-prefix path")
      val (owner, hp) = ByteString(entryKey).splitAt(ownerLength)
      PositionKey(Option.when(ownerLength > 0)(owner), hp)
