package com.chipprbots.ethereum.db.dataSource

import java.nio.file.Files
import java.nio.file.Path

import cats.effect.IO

import scala.collection.immutable.ArraySeq
import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import fs2.Stream
import org.rocksdb.*

import com.chipprbots.ethereum.db.dataSource.DataSource.*
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.IterationError

/** A database opened read-only (RocksDB `openReadOnly`), for tools that look at a datadir a node may be using (spec 024
  * B-798: `fukuii chains validate --datadir`).
  *
  * It never creates, migrates, repairs or writes: nothing is created when the path holds no database, RocksDB takes no
  * `LOCK` file for a read-only open (so it works while a node holds the database open, and a node can start while it is
  * open), and the log RocksDB would otherwise create and rotate in the database directory is replaced by one that
  * discards. The write-ahead log is read into memory, so what the node last wrote is seen. Every write method throws
  * [[UnsupportedOperationException]].
  *
  * Opened with the column families the database has (`listColumnFamilies`), not the ones this release knows: a database
  * from an older release lacks the newer ones, and a newer one may have more. A namespace the database lacks reads as
  * empty.
  *
  * Close it: it holds native handles.
  */
final class RocksDbReadOnly private (
    db: RocksDB,
    handles: Map[Namespace, ColumnFamilyHandle],
    private val owned: Seq[AutoCloseable]
) extends DataSource
    with AutoCloseable:

  private val readOptions = new ReadOptions().setFillCache(false)

  @volatile private var closed = false

  private def handle(namespace: Namespace): Option[ColumnFamilyHandle] = handles.get(namespace)

  private def assureOpen(): Unit =
    if closed then throw RocksDbDataSource.RocksDbDataSourceClosedException("This RocksDbReadOnly has been closed")

  /** Whether the database has this column family. */
  def hasNamespace(namespace: Namespace): Boolean = handles.contains(namespace)

  override def get(namespace: Namespace, key: Key): Option[Value] =
    getOptimized(namespace, key.toArray).map(ArraySeq.unsafeWrapArray)

  override def getOptimized(namespace: Namespace, key: Array[Byte]): Option[Array[Byte]] =
    assureOpen()
    handle(namespace).flatMap(h => Option(db.get(h, readOptions, key)))

  override def scanRange(
      namespace: Namespace,
      fromKey: Array[Byte],
      toKeyExclusive: Array[Byte]
  ): Iterator[(Array[Byte], Array[Byte])] =
    assureOpen()
    handle(namespace) match
      case None => Iterator.empty
      case Some(h) =>
        val it = db.newIterator(h, readOptions)
        try
          val buf = mutable.ArrayBuffer.empty[(Array[Byte], Array[Byte])]
          it.seek(fromKey)
          while it.isValid && java.util.Arrays.compareUnsigned(it.key(), toKeyExclusive) < 0 do
            buf += ((it.key(), it.value()))
            it.next()
          buf.iterator
        finally it.close()

  private def readOnly: Nothing = throw new UnsupportedOperationException("this database is open read-only")

  override def deleteRange(namespace: Namespace, fromKey: Array[Byte], toKeyExclusive: Array[Byte]): Unit = readOnly
  override def update(dataSourceUpdates: Seq[DataUpdate]): Unit = readOnly
  override def updateSync(dataSourceUpdates: Seq[DataUpdate]): Unit = readOnly
  override def clear(): Unit = readOnly
  override def destroy(): Unit = readOnly
  override def iterate(): Stream[IO, Either[IterationError, (Array[Byte], Array[Byte])]] = readOnly
  override def iterate(namespace: Namespace): Stream[IO, Either[IterationError, (Array[Byte], Array[Byte])]] = readOnly

  /** Frees the native handles, in the order RocksDB asks for: column families, then the database, then the rest. A
    * second call does nothing.
    */
  override def close(): Unit = synchronized {
    if !closed then
      closed = true
      try
        handles.values.foreach(_.close())
        db.close()
      finally
        readOptions.close()
        owned.reverse.foreach(_.close())
  }

object RocksDbReadOnly:

  /** Why a read-only open gave nothing. */
  enum Unavailable(val message: String):
    /** No database at the path: nothing was created. */
    case NoDatabase(path: Path) extends Unavailable(s"there is no RocksDB database at $path")

    /** There is one, and RocksDB could not open it. */
    case Unreadable(path: Path, cause: String)
        extends Unavailable(s"the RocksDB database at $path cannot be read: $cause")

  /** The most files the open keeps; a look at two column families needs few. */
  private val MaxOpenFiles = 128
  private val CacheBytes = 16L * 1024 * 1024

  /** A log that discards: RocksDB's own would create `LOG` in the database directory and rotate the old one. */
  final private class DiscardingLogger extends Logger(InfoLogLevel.HEADER_LEVEL):
    override protected def log(level: InfoLogLevel, message: String): Unit = ()

  /** Opens the database in `dir` (the datadir's `rocksdb` directory) read-only. Nothing is created when it is absent.
    */
  def open(dir: Path): Either[Unavailable, RocksDbReadOnly] =
    // CURRENT names the manifest: a directory without it holds no database, and opening it must not make one.
    if !Files.isRegularFile(dir.resolve("CURRENT")) then Left(Unavailable.NoDatabase(dir))
    else
      RocksDB.loadLibrary()
      val owned = mutable.ArrayBuffer.empty[AutoCloseable]
      try
        val path = dir.toAbsolutePath.toString
        val families =
          withResources(new Options())(listOptions => RocksDB.listColumnFamilies(listOptions, path)).asScala
        // B-1146 prototype: this reader has no number-first keys and would report every block absent.
        if families.exists(ArraySeq.unsafeWrapArray(_) == BlockLayoutPrototype.NumberByHashNamespace) then
          throw new IllegalStateException(s"it was made with ${BlockLayoutPrototype.NumberKeyedProperty}=true")
        val logger = new DiscardingLogger
        owned += logger
        val cache = new LRUCache(CacheBytes)
        owned += cache
        // The same table options as a node, as far as reading needs them: the files carry their own format, the cache is
        // only for blocks read.
        val filter = new BloomFilter(10, false)
        owned += filter
        val tableConfig = new BlockBasedTableConfig().setBlockCache(cache).setFilterPolicy(filter)
        val cfOptions = new ColumnFamilyOptions().setTableFormatConfig(tableConfig)
        owned += cfOptions
        val dbOptions = new DBOptions()
          .setCreateIfMissing(false)
          .setCreateMissingColumnFamilies(false)
          .setParanoidChecks(true)
          .setMaxOpenFiles(MaxOpenFiles)
          .setLogger(logger)
        owned += dbOptions
        val descriptors = families.map(name => new ColumnFamilyDescriptor(name, cfOptions)).asJava
        val opened = new java.util.ArrayList[ColumnFamilyHandle]()
        val db = RocksDB.openReadOnly(dbOptions, path, descriptors, opened)
        val byName =
          families.zip(opened.asScala).map((name, h) => (ArraySeq.unsafeWrapArray(name): Namespace) -> h).toMap
        Right(new RocksDbReadOnly(db, byName, owned.toSeq))
      catch
        case NonFatal(e) =>
          owned.reverse.foreach(r =>
            try r.close()
            catch case NonFatal(_) => ()
          )
          Left(Unavailable.Unreadable(dir, Option(e.getMessage).getOrElse(e.toString)))

  private def withResources[R <: AutoCloseable, A](r: R)(f: R => A): A =
    try f(r)
    finally r.close()
