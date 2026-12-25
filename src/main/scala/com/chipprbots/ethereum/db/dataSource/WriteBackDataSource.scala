package com.chipprbots.ethereum.db.dataSource

import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock

import cats.effect.IO

import scala.collection.immutable.ArraySeq
import scala.collection.mutable.ArrayBuffer
import scala.concurrent.duration.*
import scala.util.control.NonFatal

import com.typesafe.config.Config as TsConfig
import fs2.Stream

import com.chipprbots.ethereum.db.dataSource.DataSource.*
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.IterationError
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource.RocksDbDataSourceException
import com.chipprbots.ethereum.utils.Logger

/** A write-back buffer above the database, for a bulk import (B-1128). Inside [[buffered]] every `update` is merged
  * into an overlay in memory, reads look there first, and the overlay is written below as '''one''' atomic batch when
  * it reaches its byte budget or its age, and at the end. Outside [[buffered]] it holds nothing and every call goes
  * straight to `below`.
  *
  * A block rewrites the rows near the root of the state, and its commit prunes what an older block wrote (changeset
  * records on the unified layout; snapshot, death and undo rows under basic pruning). Merged over a window much longer
  * than the retention, a row rewritten in every block is written once, and what is written and deleted inside the
  * window never reaches the disk when a read had found it absent below.
  *
  * '''The invariant.''' What `below` holds is always the result of an exact prefix of the sequence of `update` calls,
  * across all namespaces: a flush writes everything the overlay holds or nothing, and no entry is ever written or
  * evicted on its own. That is what the retired `pruning.mode = inmemory` did not keep (#1692: its LRU wrote nodes one
  * at a time).
  *
  * '''Where a flush falls.''' At the start of an `update`, before that update is merged, so the disk holds whole
  * `update` calls. It relies on this: any prefix of the `update` calls of an import is a state a crash can leave
  * without this class too, the log being recovered as a prefix (`RocksDbDataSource.WalRecoveryMode`). A block's state,
  * the block, its receipts, its undo record and the best-block pointer are one such call
  * (`BlockExecution.executeAndAdoptBlockIf`, `StagedBlockState.commitWith`), so a flush never splits a block. On the
  * unified layout the prune's deletes, the changeset record, the anchor and the block's own records are that one call
  * too (`PathStateStorage.commitInPlace`, and each batch of a head move), so a flush never falls between a commit and
  * its prune. Under basic pruning on the hash layout the prune is a later call of its own, and a flush can fall between
  * the two, as a crash can without this class.
  *
  * '''What a crash costs.''' The blocks since the last flush, which the node imports again; never consistency. Every
  * flush inside a scope is fsynced, so this holds for a power loss too, not only for a killed process (B-1143). The
  * fsync is made under the database's write lock: one per flush, so one per byte budget or age.
  *
  * '''Threads.''' `writer` serialises everything that changes `below` or replaces the overlay. The overlay's own lock
  * is held for a merge and for a lookup, never while `below` is called, so that a reader that already holds the
  * database's lock (`RocksDbDataSource.whileFree`) cannot deadlock with a flush. A flush leaves the overlay readable
  * until the write below has returned, and only then replaces it: no key vanishes meanwhile.
  *
  * '''Memory.''' The budget counts the writes held, keys, values and per-entry overhead, on the heap. What reads learnt
  * absent below is counted apart, up to a quarter of the budget, and forgotten past it: it never brings a flush closer.
  * A flush builds a write batch of up to the budget off the heap, which RocksDB copies into its memtables.
  *
  * '''Failure.''' A flush that fails throws, and the overlay stays: the update that triggered it is not merged, and the
  * next one tries again.
  */
final class WriteBackDataSource(
    val below: DataSource,
    maxBytes: Long,
    maxAge: FiniteDuration,
    nanoTime: () => Long = () => System.nanoTime()
) extends DataSource
    with Logger:
  import WriteBackDataSource.*

  private val writer = new ReentrantLock()

  /** What the disk holds after a flush, for its log line: the importer says which block is durable. */
  @volatile var durableMark: () => String = () => ""

  /** What this buffer holds at most, and for how long: for the importer's first line. */
  def budgetBytes: Long = maxBytes
  def maxAgeOf: FiniteDuration = maxAge

  /** `None` when nothing is buffered, nor may be: reads go straight below. Replaced under `writer`. */
  @volatile private var overlay: Option[Overlay] = None

  // both guarded by `writer`
  private var scopes = 0
  private var closed = false

  private def writing[A](body: => A): A =
    writer.lock()
    try body
    finally writer.unlock()

  private def freshOverlay: Option[Overlay] =
    Option.when(scopes > 0 && !closed)(new Overlay(maxBytes, nanoTime))

  /** Runs `body` with writes buffered, and flushes, fsynced, before it returns or throws. Scopes may nest or overlap;
    * the last to end flushes. A failed final flush is thrown, also when `body` succeeded.
    */
  def buffered[A](body: => A): A =
    begin()
    val result =
      try body
      catch
        case failure: Throwable =>
          try end()
          catch case NonFatal(flush) => failure.addSuppressed(flush)
          throw failure
    end()
    result

  /** The two ends of [[buffered]], which is how they are paired; apart for a test that never reaches the second. */
  private[dataSource] def begin(): Unit = writing {
    scopes += 1
    if overlay.isEmpty then overlay = freshOverlay
  }

  private[dataSource] def end(): Unit = writing {
    scopes -= 1
    if scopes == 0 && !closed then flushWith(Nil, sync = true)
  }

  /** Writes everything buffered below, in one fsynced batch. A no-op when nothing is. */
  def flush(): Unit = writing {
    if overlay.exists(_.hasWrites) then flushWith(Nil, sync = true)
  }

  /** The overlay's writes and then `extra`, in one atomic batch. Called under `writer`. */
  private def flushWith(extra: Seq[DataUpdate], sync: Boolean): Unit =
    overlay match
      case None => if sync then below.updateSync(extra) else below.update(extra)
      case Some(held) =>
        held.seal()
        val started = System.nanoTime()
        try
          val (updates, payload) = held.updates
          if sync || updates.nonEmpty || extra.nonEmpty then writeBelow(updates ++ extra, sync, payload)
        catch
          case failure: Throwable =>
            held.keepAfterFailure()
            log.error(
              s"Write-back buffer: the flush of ${held.writes} entries (${mib(held.bytes)} MiB) failed; they stay " +
                "in memory and nothing was dropped",
              failure
            )
            throw failure
        // Only now: until the write returned, readers found these entries in `held`.
        overlay = freshOverlay
        if held.hasWrites then
          val nanos = System.nanoTime() - started
          WriteBackMetrics.recordFlush(held.writes, nanos)
          // not after an unsynced write: a failed final flush leaves entries that the next pass-through update writes
          val durable =
            try if sync then durableMark() else ""
            catch case NonFatal(e) => s"(what is durable could not be read: $e)"
          log.info(
            s"Write-back buffer flushed: ${held.writes} entries, ${mib(held.bytes)} MiB, ${nanos / 1000000} ms; " +
              s"${held.cancelled} written and deleted before reaching the disk. $durable".trim
          )
        WriteBackMetrics.holds(0L, 0L)

  private def writeBelow(updates: Seq[DataUpdate], sync: Boolean, payload: Long): Unit =
    below match
      case rocks: RocksDbDataSource => rocks.writeReserving(updates, sync, payload)
      case other                    => if sync then other.updateSync(updates) else other.update(updates)

  // ---- writes ----

  override def update(dataSourceUpdates: Seq[DataUpdate]): Unit = writing {
    if scopes == 0 || closed then flushWith(dataSourceUpdates, sync = false)
    else
      if overlay.exists(_.isDue(maxAge)) then flushWith(Nil, sync = true)
      overlay.foreach { held =>
        held.merge(dataSourceUpdates)
        WriteBackMetrics.holds(held.bytes + held.absentBytes, held.writes)
      }
  }

  /** Everything buffered before it and its own updates, in one fsynced batch. */
  override def updateSync(dataSourceUpdates: Seq[DataUpdate]): Unit = writing {
    flushWith(dataSourceUpdates, sync = true)
  }

  /** The range tombstone does not go into a batch, so what was written before it is flushed first. */
  override def deleteRange(namespace: Namespace, fromKey: Array[Byte], toKeyExclusive: Array[Byte]): Unit = writing {
    flush()
    below.deleteRange(namespace, fromKey, toKeyExclusive)
  }

  // ---- reads ----

  override def get(namespace: Namespace, key: Key): Option[Value] =
    if overlay.isEmpty then below.get(namespace, key)
    else getOptimized(namespace, key.toArray).map(ArraySeq.unsafeWrapArray(_))

  override def getOptimized(namespace: Namespace, key: Array[Byte]): Option[Array[Byte]] =
    readOne(namespace, key)(below.getOptimized(namespace, key))

  override def getOptimizedNoFill(namespace: Namespace, key: Array[Byte]): Option[Array[Byte]] =
    readOne(namespace, key)(below.getOptimizedNoFill(namespace, key))

  private def readOne(namespace: Namespace, key: Array[Byte])(read: => Option[Array[Byte]]): Option[Array[Byte]] =
    overlay match
      case None => read
      case Some(held) =>
        held.lookup(namespace, key) match
          case null => // not held: if it was flushed since the lookup, the write below has returned
            val found = read
            if found.isEmpty then held.learnAbsent(namespace, key)
            found
          case entry: Put => Some(entry.value.clone())
          case _          => None

  override def multiGetOptimized(namespace: Namespace, keys: Seq[Array[Byte]]): Seq[Option[Array[Byte]]] =
    readMany(namespace, keys)(below.multiGetOptimized(namespace, _))

  override def multiGetOptimizedNoFill(namespace: Namespace, keys: Seq[Array[Byte]]): Seq[Option[Array[Byte]]] =
    readMany(namespace, keys)(below.multiGetOptimizedNoFill(namespace, _))

  /** All the keys at one moment, as RocksDB's batched read gives them: the overlay's part is one lookup, and what is
    * below does not change for a key the overlay does not hold until the overlay is replaced. When it was, meanwhile,
    * the read is made again.
    */
  @annotation.tailrec
  private def readMany(namespace: Namespace, keys: Seq[Array[Byte]])(
      read: Seq[Array[Byte]] => Seq[Option[Array[Byte]]]
  ): Seq[Option[Array[Byte]]] =
    overlay match
      case None => read(keys)
      case Some(held) =>
        val wanted = keys.toArray
        val found = held.lookupAll(namespace, wanted)
        val missing = wanted.indices.filter(found(_) == null)
        val fetched = if missing.isEmpty then Nil else read(missing.map(wanted(_)))
        if missing.nonEmpty && !overlay.exists(_ eq held) then readMany(namespace, keys)(read)
        else
          val results = found.map {
            case entry: Put => Some(entry.value.clone())
            case _          => None
          }
          missing.iterator.zip(fetched.iterator).foreach { (at, value) =>
            results(at) = value
            if value.isEmpty then held.learnAbsent(namespace, wanted(at))
          }
          ArraySeq.unsafeWrapArray(results)

  override def scanRange(
      namespace: Namespace,
      fromKey: Array[Byte],
      toKeyExclusive: Array[Byte]
  ): Iterator[(Array[Byte], Array[Byte])] =
    scanRangeLimit(namespace, fromKey, toKeyExclusive, Int.MaxValue)

  /** The rows below with the overlay's laid over them, at one moment as in [[readMany]]. Not a flush: on the unified
    * layout the commit of a block scans the storage rows of every account the block removed
    * (`PathNodeStorage.storageRows`): self-destructed ones, and from EIP-158 on touched empty ones. The overlay hides
    * or repeats at most as many rows below as it holds in the range, so that many more are asked for.
    */
  override def scanRangeLimit(
      namespace: Namespace,
      fromKey: Array[Byte],
      toKeyExclusive: Array[Byte],
      limit: Int
  ): Iterator[(Array[Byte], Array[Byte])] =
    overlay match
      case None => below.scanRangeLimit(namespace, fromKey, toKeyExclusive, limit)
      case Some(held) =>
        val (laidOver, notHidden) = held.range(namespace, fromKey, toKeyExclusive)
        val ask = (limit.toLong + laidOver.size).min(Int.MaxValue.toLong).toInt
        // not where a range delete that is still held hides what is below
        val rows = notHidden match
          case Seq((from, until)) => below.scanRangeLimit(namespace, from, until, ask)
          case parts =>
            parts.iterator.flatMap((from, until) => below.scanRangeLimit(namespace, from, until, ask)).take(ask)
        if !overlay.exists(_ eq held) then scanRangeLimit(namespace, fromKey, toKeyExclusive, limit)
        else if laidOver.isEmpty then rows
        else
          val merged = new java.util.TreeMap[Array[Byte], Array[Byte]](KeyOrder)
          rows.foreach((key, value) => merged.put(key, value))
          laidOver.foreach { (key, value) =>
            value match
              case Some(bytes) => merged.put(key.clone(), bytes.clone())
              case None        => merged.remove(key)
          }
          import scala.jdk.CollectionConverters.*
          merged.entrySet.iterator.asScala.map(row => (row.getKey, row.getValue)).take(limit)

  /** The first of the overlay's writes and of the rows below, at one moment as in [[readMany]]. A row below that the
    * overlay removes is passed over, by one more seek for each; one that it overwrites is not met, because the seek
    * below ends at the first key the overlay puts.
    */
  override def firstInRange(
      namespace: Namespace,
      fromKey: Array[Byte],
      toKeyExclusive: Array[Byte]
  ): Option[(Array[Byte], Array[Byte])] =
    overlay match
      case None => below.firstInRange(namespace, fromKey, toKeyExclusive)
      case Some(held) =>
        val (laidOver, notHidden) = held.range(namespace, fromKey, toKeyExclusive)
        val firstPut = laidOver.collectFirst { case (key, Some(value)) => (key, value) }
        def removed(key: Array[Byte]): Boolean =
          laidOver.exists((held, value) => value.isEmpty && java.util.Arrays.equals(held, key))
        @annotation.tailrec
        def seek(from: Array[Byte], until: Array[Byte]): Option[(Array[Byte], Array[Byte])] =
          val end = firstPut.fold(until)((key, _) => if KeyOrder.compare(key, until) < 0 then key else until)
          if KeyOrder.compare(from, end) >= 0 then None
          else
            below.firstInRange(namespace, from, end) match
              // the least key above it
              case Some((key, _)) if removed(key) => seek(key :+ 0.toByte, until)
              case answer                         => answer
        val found = notHidden.iterator.map(seek).collectFirst { case Some(row) => row }
        if !overlay.exists(_ eq held) then firstInRange(namespace, fromKey, toKeyExclusive)
        else found.orElse(firstPut.map((key, value) => (key.clone(), value.clone())))

  // A walk of a whole column family is made below alone, so what is buffered is flushed first. No import makes one.

  override def iterate(): Stream[IO, Either[IterationError, (Array[Byte], Array[Byte])]] =
    Stream.exec(IO.blocking(flush())) ++ below.iterate()

  override def iterate(namespace: Namespace): Stream[IO, Either[IterationError, (Array[Byte], Array[Byte])]] =
    Stream.exec(IO.blocking(flush())) ++ below.iterate(namespace)

  // ---- the rest ----

  /** Not under `writer`: a compaction can take hours. */
  override def compactRange(namespace: Namespace, fromKey: Array[Byte], toKeyExclusive: Array[Byte]): Unit =
    flush()
    below.compactRange(namespace, fromKey, toKeyExclusive)

  override def clear(): Unit = writing {
    overlay = None
    below.clear()
    closed = false
    overlay = freshOverlay
  }

  /** Flushes, fsynced, and closes. When the flush fails the database is closed all the same, and the failure is thrown:
    * the disk then holds what the last flush left, a prefix, as after a crash.
    */
  override def close(): Unit = writing {
    var failure: Option[Throwable] = None
    try if overlay.exists(_.hasWrites) then flushWith(Nil, sync = true)
    catch case flush: Throwable => failure = Some(flush)
    closed = true
    overlay = None
    try below.close()
    catch
      case close: Throwable =>
        failure.foreach(close.addSuppressed)
        throw close
    failure.foreach(throw _)
  }

  /** Deletes the database: what is buffered goes with it. */
  override def destroy(): Unit = writing {
    closed = true
    overlay = None
    below.destroy()
  }

object WriteBackDataSource:

  /** `body` with its writes buffered, when `dataSource` can. */
  def buffered[A](dataSource: DataSource)(body: => A): A =
    dataSource match
      case buffer: WriteBackDataSource => buffer.buffered(body)
      case _                           => body

  /** The RocksDB under `dataSource`, for its statistics and its compaction. What is buffered is not in it: a read of
    * data goes through `dataSource`, or through [[flushedRocksDb]].
    */
  def rocksDb(dataSource: DataSource): Option[RocksDbDataSource] =
    dataSource match
      case rocks: RocksDbDataSource    => Some(rocks)
      case buffer: WriteBackDataSource => rocksDb(buffer.below)
      case _                           => None

  /** [[rocksDb]] with everything buffered so far written to it, for a scan the `DataSource` contract has no name for.
    */
  def flushedRocksDb(dataSource: DataSource): Option[RocksDbDataSource] =
    dataSource match
      case buffer: WriteBackDataSource => buffer.flush()
      case _                           => ()
    rocksDb(dataSource)

  /** `RocksDbDataSource.seekFrom`, flushing first when the stream is run; empty with no RocksDB underneath. */
  def seekFrom(
      dataSource: DataSource,
      namespace: Namespace,
      startKey: Array[Byte]
  ): Stream[IO, Either[IterationError, (Array[Byte], Array[Byte])]] =
    dataSource match
      case rocks: RocksDbDataSource => rocks.seekFrom(namespace, startKey)
      case buffer: WriteBackDataSource =>
        Stream.exec(IO.blocking(buffer.flush())) ++ seekFrom(buffer.below, namespace, startKey)
      case _ => Stream.empty

  private val MiB: Long = 1024L * 1024
  private def mib(bytes: Long): Long = bytes / MiB

  /** What an entry costs on the heap beside its key's and value's bytes: the map's node and table slot (~44), the key
    * object and the headers of the two arrays (~64), the entry (24), and the pair a flush makes of it (~28).
    */
  private[dataSource] val EntryOverhead: Long = 160L

  /** RocksDB's order of keys: unsigned, a prefix first. */
  private val KeyOrder: java.util.Comparator[Array[Byte]] = (a, b) => java.util.Arrays.compareUnsigned(a, b)

  final private class ByteKey(val bytes: Array[Byte]):
    // a mixing hash: `Arrays.hashCode` of the short keys of the account trie's rows (a hex-prefix path of 1 to 4 bytes)
    // spreads over a few thousand values, and their bins in the map turn into trees (B-1142)
    private val hash = scala.util.hashing.MurmurHash3.bytesHash(bytes)
    override def hashCode: Int = hash
    override def equals(other: Any): Boolean = other match
      case that: ByteKey => hash == that.hash && java.util.Arrays.equals(bytes, that.bytes)
      case _             => false

  /** What the overlay knows of a key. */
  sealed private trait Entry

  /** To be written. `absentBelow`: the database is known not to hold the key, so a removal needs no tombstone. */
  final private class Put(val value: Array[Byte], val absentBelow: Boolean) extends Entry

  /** To be deleted: the database holds the key, or may. */
  private case object Removed extends Entry

  /** A read found the database does not hold the key. Nothing to write. */
  private case object Absent extends Entry

  /** The keys from `from` up to, and without, `until`. */
  final private case class KeyRange(from: Array[Byte], until: Array[Byte]):
    def holds(key: Array[Byte]): Boolean = KeyOrder.compare(from, key) <= 0 && KeyOrder.compare(key, until) < 0

    /** They share a key, or one ends where the other begins. */
    def touches(otherFrom: Array[Byte], otherUntil: Array[Byte]): Boolean =
      KeyOrder.compare(from, otherUntil) <= 0 && KeyOrder.compare(otherFrom, until) <= 0
    def and(other: KeyRange): KeyRange =
      KeyRange(
        if KeyOrder.compare(from, other.from) <= 0 then from else other.from,
        if KeyOrder.compare(until, other.until) >= 0 then until else other.until
      )

  /** What is held of one column family. */
  final private class Family:
    val entries = new java.util.HashMap[ByteKey, Entry]()

    /** The keys of `entries` in order, from the first range read of the family on: only a family that is scanned pays
      * for the order.
      */
    private var inOrder: Option[java.util.TreeSet[Array[Byte]]] = None

    /** The ranges deleted and not yet written, in order and apart from each other. A key of `entries` inside one was
      * written after it.
      */
    var ranges: Vector[KeyRange] = Vector.empty

    def put(key: ByteKey, entry: Entry): Entry | Null =
      inOrder.foreach(_.add(key.bytes))
      entries.put(key, entry)

    def drop(key: ByteKey): Unit =
      inOrder.foreach(_.remove(key.bytes))
      entries.remove(key): Unit

    def keysBetween(from: Array[Byte], until: Array[Byte]): java.util.SortedSet[Array[Byte]] =
      val keys = inOrder.getOrElse {
        val sorted = new java.util.TreeSet[Array[Byte]](KeyOrder)
        entries.keySet.forEach(key => sorted.add(key.bytes): Unit)
        inOrder = Some(sorted)
        sorted
      }
      if KeyOrder.compare(from, until) >= 0 then java.util.Collections.emptySortedSet() else keys.subSet(from, until)

    def dropAbsent(onDrop: ByteKey => Unit): Unit =
      val gone = ArrayBuffer.empty[ByteKey]
      entries.forEach((key, entry) => if entry eq Absent then gone += key)
      gone.foreach { key =>
        drop(key)
        onDrop(key)
      }

  /** One window of merged writes. Its maps are guarded by its lock; the counters are written under it by the one writer
    * and read by the writer.
    */
  final private class Overlay(maxBytes: Long, nanoTime: () => Long):
    private val lock = new ReentrantReadWriteLock()
    private val families = new java.util.HashMap[Namespace, Family]()

    /** The families of one-byte namespaces (every namespace of the node), by that byte: a read finds its family without
      * hashing the namespace, which is an `IndexedSeq[Byte]` whose `hashCode` is a `MurmurHash3.seqHash` over boxed
      * bytes (B-1142). Filled with `families`, under the write lock; read under either lock.
      */
    private val byFirstByte = new Array[Family | Null](256)

    private def familyAt(namespace: Namespace): Family | Null =
      if namespace.length == 1 then byFirstByte(namespace(0) & 0xff) else families.get(namespace)
    // no change to it, and nothing learnt from the database, while it is being written
    private var isSealed = false
    // false once a write below failed: it may have landed all the same, so what was known absent no longer is
    private var knowsBelow = true
    private var broken: Option[Throwable] = None
    private var firstWrite: Option[Long] = None

    /** The writes held: what the budget is spent on. */
    var bytes: Long = 0L

    /** What reads learnt absent below (`learnAbsent`): counted apart, never toward a flush. */
    @volatile var absentBytes: Long = 0L
    var writes: Long = 0L
    var cancelled: Long = 0L

    def hasWrites: Boolean = firstWrite.isDefined

    def isDue(maxAge: FiniteDuration): Boolean =
      hasWrites && (bytes >= maxBytes || firstWrite.exists(at => nanoTime() - at >= maxAge.toNanos))

    private def reading[A](body: => A): A =
      lock.readLock().lock()
      try
        refuseIfBroken()
        body
      finally lock.readLock().unlock()

    private def changing[A](body: => A): A =
      lock.writeLock().lock()
      try body
      finally lock.writeLock().unlock()

    /** Half a batch must be neither read nor written: once a merge has failed, only what is on disk counts. */
    private def refuseIfBroken(): Unit =
      broken.foreach { cause =>
        throw RocksDbDataSourceException("The write-back buffer failed in the middle of an update", cause)
      }

    private def entryOf(namespace: Namespace, key: ByteKey): Entry | Null =
      val family = familyAt(namespace)
      if family == null then null
      else
        val entry = family.entries.get(key)
        if entry == null && family.ranges.exists(_.holds(key.bytes)) then Removed else entry

    def lookup(namespace: Namespace, key: Array[Byte]): Entry | Null =
      val wanted = new ByteKey(key)
      reading(entryOf(namespace, wanted))

    def lookupAll(namespace: Namespace, keys: Array[Array[Byte]]): Array[Entry | Null] =
      reading(keys.map(key => entryOf(namespace, new ByteKey(key))))

    /** The writes held in `[from, until)`: the value, or `None` for a removal; and the parts of it where what is below
      * is not hidden by a range delete that is held. Both at one moment. Under the write lock: the first one sorts the
      * family's keys.
      */
    def range(
        namespace: Namespace,
        from: Array[Byte],
        until: Array[Byte]
    ): (Seq[(Array[Byte], Option[Array[Byte]])], Seq[(Array[Byte], Array[Byte])]) = changing {
      refuseIfBroken()
      val found = ArrayBuffer.empty[(Array[Byte], Option[Array[Byte]])]
      val family = familyAt(namespace)
      if family != null then
        family.keysBetween(from, until).forEach { key =>
          family.entries.get(new ByteKey(key)) match
            case put: Put => found += key -> Some(put.value)
            case Removed  => found += key -> None
            case _        => ()
        }
      (found.toSeq, visibleBelow(family, from, until))
    }

    /** The database was read and does not hold `key`. It still does not: nothing was written to it since this overlay
      * began, or it is sealed. Not kept past the budget, which reads alone must not exceed.
      */
    def learnAbsent(namespace: Namespace, key: Array[Byte]): Unit = changing {
      if !isSealed && knowsBelow then
        val (family, wanted) = (familyOf(namespace), new ByteKey(key.clone()))
        if !family.entries.containsKey(wanted) then
          // Past its share the knowledge is forgotten, never flushed for: a write of a key read as absent before it
          // then takes a tombstone if it is removed, as any other does. A held write keeps what it knew.
          if absentBytes + EntryOverhead + key.length > maxBytes / 4 then forgetAbsent()
          replace(family, wanted, Absent)
    }

    private def forgetAbsent(): Unit =
      families.values.forEach(_.dropAbsent(key => account(key, Absent, -1)))
      WriteBackMetrics.recordAbsentForgotten()

    private def familyOf(namespace: Namespace): Family =
      val held = familyAt(namespace)
      if held != null then held
      else
        val made = families.computeIfAbsent(namespace, _ => new Family)
        if namespace.length == 1 then byFirstByte(namespace(0) & 0xff) = made
        made

    /** One `update` call, seen by readers whole or not at all, in its own order. */
    def merge(updates: Seq[DataUpdate]): Unit = changing {
      refuseIfBroken()
      if firstWrite.isEmpty then firstWrite = Some(nanoTime())
      try
        updates.foreach {
          case DataSourceUpdate(namespace, toRemove, toUpsert) =>
            val family = familyOf(namespace)
            toRemove.foreach(key => remove(family, new ByteKey(key.toArray)))
            toUpsert.foreach((key, value) => put(family, new ByteKey(key.toArray), value.toArray))
          case DataSourceUpdateOptimized(namespace, toRemove, toUpsert) =>
            // copied: the caller's arrays are its own again once an update returns
            val family = familyOf(namespace)
            toRemove.foreach(key => remove(family, new ByteKey(key.clone())))
            toUpsert.foreach((key, value) => put(family, new ByteKey(key.clone()), value.clone()))
          case DataSourceRangeDelete(namespace, fromKey, untilKey) =>
            if KeyOrder.compare(fromKey, untilKey) < 0 then
              removeRange(familyOf(namespace), fromKey.clone(), untilKey.clone())
        }
      catch
        case failure: Throwable =>
          broken = Some(failure)
          throw failure
    }

    private def put(family: Family, key: ByteKey, value: Array[Byte]): Unit =
      val absentBelow = family.entries.get(key) match
        case known: Put => known.absentBelow
        case Absent     => true
        case _          => false
      replace(family, key, new Put(value, absentBelow))

    private def remove(family: Family, key: ByteKey): Unit =
      family.entries.get(key) match
        case known: Put if known.absentBelow =>
          family.drop(key)
          account(key, known, -1)
          cancelled += 1
          WriteBackMetrics.recordCancelled()
        case Absent => ()
        case _      => replace(family, key, Removed)

    /** What is held in the range is dropped, and the range is held in its place: until the flush it hides what is
      * below, and the flush writes it before the family's keys, so that one put after it stays.
      */
    private def removeRange(family: Family, from: Array[Byte], until: Array[Byte]): Unit =
      val keys = new java.util.ArrayList(family.keysBetween(from, until))
      keys.forEach { bytes =>
        val key = new ByteKey(bytes)
        val entry = family.entries.get(key)
        // what is known absent stays known: the range takes nothing back
        if entry != Absent then
          family.drop(key)
          account(key, entry.asInstanceOf[Entry], -1)
          if entry.isInstanceOf[Put] then
            cancelled += 1
            WriteBackMetrics.recordCancelled()
      }
      def cost(range: KeyRange): Long = EntryOverhead + range.from.length + range.until.length
      val (joined, apart) = family.ranges.partition(_.touches(from, until))
      val whole = joined.foldLeft(KeyRange(from, until))(_.and(_))
      bytes += cost(whole) - joined.iterator.map(cost).sum
      writes += 1 - joined.size
      family.ranges = (apart :+ whole).sortWith((a, b) => KeyOrder.compare(a.from, b.from) < 0)

    /** The parts of `[from, until)` that no held range delete hides, in order: where a scan looks below. */
    private def visibleBelow(
        family: Family | Null,
        from: Array[Byte],
        until: Array[Byte]
    ): Seq[(Array[Byte], Array[Byte])] =
      if family == null || family.ranges.isEmpty then Seq(from -> until)
      else
        val parts = ArrayBuffer.empty[(Array[Byte], Array[Byte])]
        var at = from
        family.ranges.foreach { range =>
          if KeyOrder.compare(range.from, until) < 0 && KeyOrder.compare(range.until, at) > 0 then
            if KeyOrder.compare(at, range.from) < 0 then parts += at -> range.from
            at = range.until
        }
        if KeyOrder.compare(at, until) < 0 then parts += at -> until
        parts.toSeq

    private def replace(family: Family, key: ByteKey, entry: Entry): Unit =
      val before = family.put(key, entry)
      if before != null then account(key, before, -1)
      account(key, entry, 1)

    private def account(key: ByteKey, entry: Entry, sign: Int): Unit =
      val valueBytes = entry match
        case put: Put => put.value.length
        case _        => 0
      val cost = sign * (EntryOverhead + key.bytes.length + valueBytes)
      if entry == Absent then absentBytes += cost
      else
        bytes += cost
        writes += sign

    /** From here until it is replaced, or [[keepAfterFailure]], it does not change. */
    def seal(): Unit = changing {
      refuseIfBroken()
      isSealed = true
    }

    /** The write below failed: the entries stay, and nothing known of the database is relied on any more. */
    def keepAfterFailure(): Unit = changing {
      knowsBelow = false
      families.values.forEach { family =>
        family.dropAbsent(key => account(key, Absent, -1))
      }
      families.values.forEach { family =>
        family.entries.replaceAll((_, entry) =>
          entry match
            case put: Put if put.absentBelow => new Put(put.value, absentBelow = false)
            case other                       => other
        )
      }
      isSealed = false
    }

    /** Every write, a key once, and the bytes a write batch of them takes. The arrays are the overlay's own. */
    def updates: (Seq[DataUpdate], Long) =
      val all = ArrayBuffer.empty[DataUpdate]
      var payload = 0L
      families.forEach { (namespace, family) =>
        val removes = ArrayBuffer.empty[Array[Byte]]
        val upserts = ArrayBuffer.empty[(Array[Byte], Array[Byte])]
        // before the keys: one that was put after its range was deleted is written over it
        family.ranges.foreach { range =>
          all += DataSourceRangeDelete(namespace, range.from, range.until)
          payload += BatchRecordOverhead + range.from.length + range.until.length
        }
        family.entries.forEach { (key, entry) =>
          entry match
            case put: Put =>
              upserts += key.bytes -> put.value
              payload += BatchRecordOverhead + key.bytes.length + put.value.length
            case Removed =>
              removes += key.bytes
              payload += BatchRecordOverhead + key.bytes.length
            case Absent => ()
        }
        if removes.nonEmpty || upserts.nonEmpty then
          all += DataSourceUpdateOptimized(namespace, removes.toSeq, upserts.toSeq)
      }
      (all.toSeq, payload)

  /** A record of a RocksDB write batch beside its bytes: a type, the column family, and two lengths. */
  private val BatchRecordOverhead: Long = 12L

/** `fukuii.db.write-back-buffer`.
  *
  * @param maxBytes
  *   what the buffer may hold on the heap, overhead included, before it is flushed
  * @param maxAge
  *   how old the oldest unwritten write may be when the next one flushes: the most import time a crash costs
  */
final case class WriteBackSettings(enabled: Boolean, maxBytes: Long, maxAge: FiniteDuration):

  /** [[maxBytes]], but never over an eighth of the heap: the decoded-node cache and the block under execution live
    * there too. With what reads learnt absent (a quarter more) the buffer holds at most 5/32 of `-Xmx`, and a flush
    * needs up to the budget again off the heap for its write batch, and once more in the memtables it is copied into.
    */
  def budget(maxHeap: Long): Long = maxBytes.min(maxHeap / 8).min(Int.MaxValue.toLong).max(1L)

object WriteBackSettings:

  /** The section under `db`; a missing key, or section, is its default. */
  def fromConfig(db: TsConfig): WriteBackSettings =
    def at[A](key: String, default: A)(read: String => A): A =
      val path = s"write-back-buffer.$key"
      if db.hasPath(path) then read(path) else default
    WriteBackSettings(
      enabled = at("enabled", true)(db.getBoolean),
      maxBytes = at("max-bytes", 256L * 1024 * 1024)(db.getBytes(_).longValue),
      maxAge = at("max-age", 5.minutes)(path => db.getDuration(path).toMillis.millis)
    )
