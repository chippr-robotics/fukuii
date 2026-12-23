package com.chipprbots.ethereum.db.dataSource

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReferenceArray
import java.util.concurrent.atomic.LongAdder

import scala.collection.immutable.ArraySeq
import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import boopickle.Default.Unpickle
import org.rocksdb.*

import com.chipprbots.ethereum.db.dataSource.DataSource.Namespace
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.RocksDbDataSourceException
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.utils.ByteUtils.byteSequenceToBuffer
import com.chipprbots.ethereum.utils.Picklers.given

/** B-1146: a MEASUREMENT PROTOTYPE, not for merge. Two independent switches, both JVM system properties and both to be
  * given at every open of a datadir:
  *
  *   - [[NumberKeyedProperty]] (`true`/`false`, default `false`): headers, bodies, receipts and chain weights are
  *     stored under `number (8 bytes, big endian) ++ hash` ([[NumberKeyedBlocks]]);
  *   - [[TuningProperty]] (`none`/`universal`/`blob`, default `none`): RocksDB options of those families. The files
  *     hold both forms, so this one may differ between opens; what it writes is as it was set at that open.
  */
object BlockLayoutPrototype:

  val NumberKeyedProperty: String = "fukuii.db.proto.number-keyed-blocks"
  val TuningProperty: String = "fukuii.db.proto.block-cf-tuning"

  /** hash (32) -> number (8, big endian), go-ethereum's `H`. The family exists only in a number-keyed database, and is
    * the marker of one: it is created with the database and is in its manifest.
    */
  val NumberByHashNamespace: Namespace = IndexedSeq[Byte]('H'.toByte)

  val BlockFamilies: Set[Namespace] = Set(
    Namespaces.HeaderNamespace,
    Namespaces.BodyNamespace,
    Namespaces.ReceiptsNamespace,
    Namespaces.ChainWeightNamespace
  )

  enum Tuning:
    case Off, Universal, Blob

  def numberKeyed: Boolean = sys.props.get(NumberKeyedProperty) match
    case None | Some("false") => false
    case Some("true")         => true
    case Some(other) => throw new IllegalArgumentException(s"$NumberKeyedProperty is true or false, not '$other'")

  def tuning: Tuning = sys.props.get(TuningProperty) match
    case None | Some("none") => Tuning.Off
    case Some("universal")   => Tuning.Universal
    case Some("blob")        => Tuning.Blob
    case Some(other) =>
      throw new IllegalArgumentException(s"$TuningProperty is none, universal or blob, not '$other'")

  /** Refuses a database made with the other setting of [[NumberKeyedProperty]], before it is opened. */
  def checkMarker(path: String, numberKeyed: Boolean): Unit =
    if Files.isRegularFile(Paths.get(path, "CURRENT")) then
      val options = new Options()
      val made =
        try
          RocksDB
            .listColumnFamilies(options, path)
            .asScala
            .exists(ArraySeq.unsafeWrapArray(_) == NumberByHashNamespace)
        finally options.close()
      if made != numberKeyed then
        throw RocksDbDataSourceException(
          s"The database at $path was created with $NumberKeyedProperty=$made and is opened with " +
            s"$NumberKeyedProperty=$numberKeyed: refused. Give the setting it was made with, or use a fresh datadir."
        )

  /** Whether `tuning` changes the options of this family. */
  def tunes(tuning: Tuning, namespace: Namespace): Boolean = tuning match
    case Tuning.Off  => false
    case Tuning.Blob => BlockFamilies.contains(namespace)
    case Tuning.Universal =>
      BlockFamilies.contains(namespace) || namespace == Namespaces.TransactionMappingNamespace ||
      namespace == NumberByHashNamespace

  /** Values under this many bytes stay in the SST file: the chain weights, about ten bytes each, and empty bodies. */
  val MinBlobSize: Long = 256

  def tune(tuning: Tuning, options: ColumnFamilyOptions): ColumnFamilyOptions = tuning match
    case Tuning.Off       => options
    case Tuning.Universal => options.setCompactionStyle(CompactionStyle.UNIVERSAL)
    case Tuning.Blob      =>
      // ZSTD, as the bottommost level of the plain layout has: RocksDB's default for blobs is no compression. No blob
      // garbage collection: it moves live blobs of the oldest files at each compaction, and blocks are not overwritten.
      // An expiry of history needs it on (or a range delete that empties whole blob files).
      options
        .setEnableBlobFiles(true)
        .setMinBlobSize(MinBlobSize)
        .setBlobCompressionType(CompressionType.ZSTD_COMPRESSION)

/** The number-first keys of the block families, inside [[RocksDbDataSource]] (B-1146). Callers go on giving the hash.
  *
  * '''The number of a hash''' comes from, in this order: the header of the same batch (writes); a small in-memory table
  * of hashes whose number was just seen; the `H` family. A hash commits to its number, so none of the three can be
  * stale. The table is filled by each read of the index of blocks by number, so a caller that starts from a height pays
  * no read of `H`: it is what a build whose callers pass the number along would do.
  *
  * A header's put also puts its `H` row, in the same batch. The row outlives the header (a removed block reads as
  * absent under its own key).
  */
final private[dataSource] class NumberKeyedBlocks(readNumbers: Seq[Array[Byte]] => Seq[Option[Array[Byte]]]):
  import NumberKeyedBlocks.*

  private val seen = new AtomicReferenceArray[Seen](SeenSlots)
  private val fromSeen = new LongAdder
  private val fromIndex = new LongAdder
  private val unknown = new LongAdder

  /** How the numbers of hashes were found, for the log at close. */
  def counts: String =
    s"numbers of hashes: ${fromSeen.sum} from memory, ${fromIndex.sum} read from H, ${unknown.sum} unknown hashes"

  def forget(): Unit = (0 until SeenSlots).foreach(seen.set(_, null))

  private def slot(hash: Array[Byte]): Int = ByteBuffer.wrap(hash).getInt(HashLength - 4) & (SeenSlots - 1)

  private def remember(hash: Array[Byte], number: Long): Unit = seen.set(slot(hash), new Seen(hash.clone(), number))

  private def recalled(hash: Array[Byte]): Option[Long] =
    Option(seen.get(slot(hash))).filter(s => java.util.Arrays.equals(s.hash, hash)).map(_.number)

  private def numbersOf(hashes: Seq[Array[Byte]]): Seq[Option[Long]] =
    hashes.foreach(requireHash)
    val known = hashes.map(recalled)
    val asked = hashes.zip(known).collect { case (hash, None) => hash }
    fromSeen.add((hashes.size - asked.size).toLong)
    if asked.isEmpty then known
    else
      val read = asked
        .zip(readNumbers(asked))
        .map { (hash, stored) =>
          val number = stored.map(ByteBuffer.wrap(_).getLong)
          number.fold(unknown.increment()) { n =>
            fromIndex.increment()
            remember(hash, n)
          }
          number
        }
        .iterator
      known.map(_.orElse(read.next()))

  /** One read, through `raw`, which takes the key as stored. */
  def read(namespace: Namespace, key: Array[Byte])(raw: Array[Byte] => Array[Byte]): Array[Byte] =
    if BlockLayoutPrototype.BlockFamilies.contains(namespace) then
      numbersOf(Seq(key)).head.fold(null)(number => raw(storedKey(number, key)))
    else
      val value = raw(key)
      if value != null then noteIndexRead(namespace, key, value)
      value

  /** [[read]] for many keys: one answer per key, in order. */
  def readMany(namespace: Namespace, keys: Seq[Array[Byte]])(
      raw: Seq[Array[Byte]] => Seq[Option[Array[Byte]]]
  ): Seq[Option[Array[Byte]]] =
    if BlockLayoutPrototype.BlockFamilies.contains(namespace) then
      val stored = keys.zip(numbersOf(keys)).map((hash, number) => number.map(storedKey(_, hash)))
      val found = stored.flatten
      val values = (if found.isEmpty then Nil else raw(found)).iterator
      stored.map(_.flatMap(_ => values.next()))
    else
      val values = raw(keys)
      keys.lazyZip(values).foreach((key, value) => value.foreach(noteIndexRead(namespace, key, _)))
      values

  private def noteIndexRead(namespace: Namespace, key: Array[Byte], hash: Array[Byte]): Unit =
    if namespace == Namespaces.HeightsNamespace && hash.length == HashLength && key.nonEmpty then
      remember(hash, BigInt(key).toLong)

  /** The updates with the keys as stored, the `H` rows of the headers put, and how many bytes that adds. */
  def translate(updates: Seq[DataUpdate]): (Seq[DataUpdate], Long) =
    val plain = updates.map {
      case DataSourceUpdate(namespace, remove, upsert) if BlockLayoutPrototype.BlockFamilies.contains(namespace) =>
        DataSourceUpdateOptimized(namespace, remove.map(_.toArray), upsert.map((k, v) => (k.toArray, v.toArray)))
      case other => other
    }
    val inBatch = mutable.HashMap.empty[ByteBuffer, Long]
    plain.foreach {
      case DataSourceUpdateOptimized(Namespaces.HeaderNamespace, _, headers) =>
        headers.foreach { (hash, value) =>
          requireHash(hash)
          val number = numberIn(value)
          inBatch.put(ByteBuffer.wrap(hash), number)
          remember(hash, number)
        }
      case _ => ()
    }
    var added = 0L
    def numberOf(hash: Array[Byte]): Option[Long] =
      inBatch.get(ByteBuffer.wrap(hash)).orElse(numbersOf(Seq(hash)).head)
    val translated = plain.flatMap {
      case DataSourceUpdateOptimized(namespace, remove, upsert)
          if BlockLayoutPrototype.BlockFamilies.contains(namespace) =>
        val puts = upsert.map { (hash, value) =>
          val number = numberOf(hash).getOrElse(
            throw new IllegalStateException(
              s"number-keyed blocks: '${namespace.head.toChar}' of block ${hex(hash)} is written before its header"
            )
          )
          storedKey(number, hash) -> value
        }
        // A block whose number is not known was never stored: there is nothing to delete.
        val removes = remove.flatMap(hash => numberOf(hash).map(storedKey(_, hash)))
        added += NumberLength.toLong * (puts.size + removes.size)
        val blocks = DataSourceUpdateOptimized(namespace, removes, puts)
        if namespace == Namespaces.HeaderNamespace && puts.nonEmpty then
          added += puts.size * IndexRowBytes
          val rows = puts.map((stored, _) => stored.drop(NumberLength) -> stored.take(NumberLength))
          Seq(blocks, DataSourceUpdateOptimized(BlockLayoutPrototype.NumberByHashNamespace, Nil, rows))
        else Seq(blocks)
      case other => Seq(other)
    }
    (translated, added)

  /** The key a caller of `iterate` expects: the hash. */
  def callerKey(namespace: Namespace, stored: Array[Byte]): Array[Byte] =
    if BlockLayoutPrototype.BlockFamilies.contains(namespace) then stored.drop(NumberLength) else stored

object NumberKeyedBlocks:
  private val HashLength = 32
  private val NumberLength = 8
  // a batch record's own bytes, the hash and the number
  private val IndexRowBytes: Long = 12L + HashLength + NumberLength
  private val SeenSlots = 1 << 14

  final private class Seen(val hash: Array[Byte], val number: Long)

  private def hex(bytes: Array[Byte]): String = bytes.map(b => f"$b%02x").mkString

  private def requireHash(key: Array[Byte]): Unit =
    if key.length != HashLength then
      throw new IllegalArgumentException(s"number-keyed blocks: a block key of ${key.length} bytes is not a hash")

  private def numberIn(header: Array[Byte]): Long =
    val number =
      Unpickle[BlockHeader].fromBytes(byteSequenceToBuffer(ArraySeq.unsafeWrapArray(header))).number.value
    if number.isValidLong && number >= 0 then number.toLong
    else throw new IllegalArgumentException(s"number-keyed blocks: block number $number does not fit the key")

  private def storedKey(number: Long, hash: Array[Byte]): Array[Byte] =
    ByteBuffer.allocate(NumberLength + HashLength).putLong(number).put(hash).array

  /** The first key at or above `number`: the bounds of a range scan of a block family. */
  def firstKeyAt(number: Long): Array[Byte] = ByteBuffer.allocate(NumberLength).putLong(number).array
