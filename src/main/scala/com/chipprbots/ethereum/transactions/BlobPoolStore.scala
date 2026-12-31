package com.chipprbots.ethereum.transactions

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.FiniteDuration
import scala.util.Using
import scala.util.control.NonFatal

import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.utils.TxPoolConfig

/** The pooled blob transactions with their sidecars, on disk for the next start only (B-1281): a file each in `dir`,
  * named by the transaction's hash. The pool serves from memory and never waits for this store, and nothing that goes
  * wrong here reaches it: a transaction that could not be written is only missing after a restart.
  *
  * All file work is done in order on one thread, so a delete is never overtaken by an earlier put of the same hash. A
  * file is written beside its place and moved there whole; it is not synced, since a digest finds one that a power loss
  * tore. The directory is made with the first file.
  *
  * Only regular files with a name this store gives are ever read or deleted.
  *
  * @param maxBytes
  *   the most the files take together
  * @param maxQueuedBytes
  *   the most that waits to be written: past it, a put is left out
  * @param minFreeBytes
  *   nothing is written that would leave the disk with less than this
  */
final class BlobPoolStore(
    dir: Path,
    maxBytes: Long = BlobPoolStore.MaxBytes,
    maxQueuedBytes: Long = BlobPoolStore.MaxQueuedBytes,
    minFreeBytes: Long = BlobPoolStore.MinFreeBytes,
    usableSpace: Path => Long = Files.getFileStore(_).getUsableSpace
) extends Logger:
  import BlobPoolStore.*

  private val worker = Executors.newSingleThreadExecutor { task =>
    val thread = new Thread(task, "fukuii-blob-pool-store")
    thread.setDaemon(true)
    thread
  }
  private val onWorker: ExecutionContext = ExecutionContext.fromExecutor(worker, _ => ())

  private val loading = new AtomicBoolean(false)

  /** Whether a pool has begun to load what an earlier run left. One restarted after that does not load it again, lest
    * an entry that stops the pool does so for good.
    */
  def loadStarted: Boolean = loading.get()
  def startLoad(): Unit = loading.set(true)

  private val queued = new AtomicLong(0)
  private val leftOut = new AtomicLong(0)

  /** The files' sizes by hash. On the worker only; read from the directory at the first use. */
  private lazy val sizes: mutable.Map[ByteString, Long] = listFiles()
  private var total: Long = 0L // on the worker only

  /** How many transactions were not written: no room, or an error. */
  def notWritten: Long = leftOut.get()

  def put(hash: ByteString, entry: Entry): Unit =
    val size = encodedSize(entry)
    if queued.addAndGet(size) > maxQueuedBytes then
      queued.addAndGet(-size)
      skipped(hash, "too much waits to be written")
    else
      run(s"write ${Hex.toHexString(hash.toArray)}") {
        try write(hash, entry, size)
        finally queued.addAndGet(-size): Unit
      }

  def delete(hash: ByteString): Unit = run(s"delete ${Hex.toHexString(hash.toArray)}")(remove(hash))

  def clear(): Unit = run("clear") {
    sizes.keys.toVector.foreach { hash =>
      try remove(hash)
      catch case NonFatal(e) => log.warn("Blob pool store: could not delete {}: {}", nameOf(hash), e.toString)
    }
  }

  /** What is stored, without the sidecars. Files that are not whole are deleted; one that cannot be read is left. */
  def stored(): Future[Vector[Stored]] =
    Future(sizes.keys.toVector.flatMap(hash => readable(hash)(header(hash, _))))(using onWorker)

  /** The entries of `hashes`, those that are whole by their digest: the others are deleted. */
  def read(hashes: Seq[ByteString]): Future[Vector[(ByteString, Entry)]] =
    Future(hashes.toVector.flatMap(hash => readable(hash)(whole).map(hash -> _)))(using onWorker)

  /** Finish what is queued, for at most `atMost`; nothing is taken after. False if it was not finished in time: what is
    * left then is not written, or is judged at the next start although it was to be deleted.
    */
  def close(atMost: FiniteDuration): Boolean =
    worker.shutdown()
    worker.awaitTermination(atMost.toMillis, TimeUnit.MILLISECONDS)

  private def run(what: String)(work: => Unit): Unit =
    try
      onWorker.execute { () =>
        try work
        catch case NonFatal(e) => log.warn("Blob pool store: could not {}: {}", what, e.toString)
      }
    catch case _: java.util.concurrent.RejectedExecutionException => () // closed: the node is stopping

  private def skipped(hash: ByteString, why: String): Unit =
    // the first, then ever more rarely: a full disk refuses every one
    val n = leftOut.incrementAndGet()
    if java.lang.Long.bitCount(n) == 1 then
      log.warn(
        "Blob transaction {} will not survive a restart: {} ({} so far)",
        Hex.toHexString(hash.toArray),
        why,
        n
      )

  private def write(hash: ByteString, entry: Entry, size: Long): Unit =
    val temporary = dir.resolve(nameOf(hash) + TemporarySuffix)
    try
      val known = sizes.getOrElse(hash, 0L)
      if total - known + size > maxBytes then skipped(hash, "the store is full")
      else
        if !Files.isDirectory(dir) then Files.createDirectories(dir)
        if usableSpace(dir) - size < minFreeBytes then skipped(hash, "the disk is nearly full")
        else
          Using.resource(
            FileChannel.open(
              temporary,
              StandardOpenOption.CREATE,
              StandardOpenOption.TRUNCATE_EXISTING,
              StandardOpenOption.WRITE,
              NOFOLLOW_LINKS
            )
          ) { channel =>
            val bytes = encode(entry)
            while bytes.hasRemaining do channel.write(bytes)
          }
          Files.move(temporary, fileOf(hash), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
          total += size - known
          sizes.update(hash, size)
    catch
      case NonFatal(e) =>
        skipped(hash, e.toString)
        Files.deleteIfExists(temporary): Unit

  private def remove(hash: ByteString): Unit =
    sizes.get(hash).foreach { size =>
      Files.deleteIfExists(fileOf(hash))
      sizes.remove(hash)
      total -= size
    }

  /** `decode` of the file of `hash`; a damaged one is deleted. */
  private def readable[A](hash: ByteString)(decode: FileChannel => Either[String, A]): Option[A] =
    if !sizes.contains(hash) then None
    else
      try
        Using.resource(FileChannel.open(fileOf(hash), StandardOpenOption.READ, NOFOLLOW_LINKS))(decode) match
          case Right(entry) => Some(entry)
          case Left(why) =>
            log.warn("Blob pool store: dropping {}: {}", Hex.toHexString(hash.toArray), why)
            remove(hash)
            None
      catch
        case NonFatal(e) =>
          log.warn("Blob pool store: could not read {}: {}", Hex.toHexString(hash.toArray), e.toString)
          None

  private def header(hash: ByteString, channel: FileChannel): Either[String, Stored] =
    for
      fixed <- take(channel, 0, FixedBytes)
      head <- fixedPart(fixed, channel.size())
      tx <- take(channel, FixedBytes.toLong, head.txBytes)
    yield Stored(
      hash = hash,
      local = head.local,
      arrival = head.arrival,
      tx = ByteString.fromArrayUnsafe(tx.array()),
      formBytes = head.formBytes
    )

  private def whole(channel: FileChannel): Either[String, Entry] =
    for
      fixed <- take(channel, 0, FixedBytes)
      head <- fixedPart(fixed, channel.size())
      all <- take(channel, 0, channel.size().toInt)
      bytes = all.array()
      _ <- Either.cond(
        MessageDigest.isEqual(digestOf(bytes, bytes.length - DigestBytes), bytes.takeRight(DigestBytes)),
        (),
        "its digest does not match"
      )
    yield
      val content = ByteString.fromArrayUnsafe(bytes)
      Entry(
        local = head.local,
        arrival = head.arrival,
        tx = content.slice(FixedBytes, FixedBytes + head.txBytes),
        // its own array: it stays in memory as long as the transaction is pooled
        networkForm = content.slice(FixedBytes + head.txBytes, bytes.length - DigestBytes).compact
      )

  private def listFiles(): mutable.Map[ByteString, Long] =
    val found = mutable.Map.empty[ByteString, Long]
    if Files.isDirectory(dir) then // itself possibly a link, to another disk; what is in it is not followed
      Using.resource(Files.newDirectoryStream(dir)) { files =>
        files.forEach { file =>
          val name = file.getFileName.toString
          try
            if Files.isRegularFile(file, NOFOLLOW_LINKS) then
              if name.endsWith(TemporarySuffix) && isName(name.dropRight(TemporarySuffix.length)) then
                Files.deleteIfExists(file): Unit // stopped while it was written
              else if isName(name) then found.update(ByteString(Hex.decode(name)), Files.size(file))
          catch case NonFatal(e) => log.warn("Blob pool store: passing over {}: {}", name, e.toString)
        }
      }
    total = found.valuesIterator.sum
    found

  private def fileOf(hash: ByteString): Path = dir.resolve(nameOf(hash))

object BlobPoolStore:

  /** The store of a node with its data at `datadir`: none on a chain without blob transactions (ETC, Mordor), nor where
    * `persist-blobs` is off.
    */
  def forNode(datadir: Path, pool: TxPoolConfig, chain: BlockchainConfig): Option[BlobPoolStore] =
    Option.when(pool.persistBlobs && chain.forkTimestamps.cancunTimestamp.isDefined)(
      new BlobPoolStore(datadir.resolve("blobpool"))
    )

  /** FUKUII POLICY (B-1281). */
  val MaxBytes: Long = 2L * 1024 * 1024 * 1024
  val MaxQueuedBytes: Long = 64L * 1024 * 1024
  val MinFreeBytes: Long = 4L * 1024 * 1024 * 1024

  /** @param arrival
    *   when it came to the pool, epoch milliseconds
    * @param tx
    *   the signed transaction as in a block
    * @param networkForm
    *   with its sidecar, as the pool holds it
    */
  final case class Entry(local: Boolean, arrival: Long, tx: ByteString, networkForm: ByteString)

  /** An [[Entry]] whose sidecar was not read, nor its digest checked. */
  final case class Stored(hash: ByteString, local: Boolean, arrival: Long, tx: ByteString, formBytes: Int)

  private[transactions] val TemporarySuffix = ".tmp"

  /** "FKBP", then the version of this layout: magic and version, local flag, arrival, the two lengths, the transaction,
    * the network form, and the SHA-256 of all before it.
    */
  private val Magic: Int = 0x464b4250
  private val Version: Byte = 1
  private val FixedBytes: Int = 4 + 1 + 1 + 8 + 4 + 4
  private val DigestBytes: Int = 32

  final private case class Fixed(local: Boolean, arrival: Long, txBytes: Int, formBytes: Int)

  private def encodedSize(entry: Entry): Long =
    FixedBytes.toLong + entry.tx.length + entry.networkForm.length + DigestBytes

  private def encode(entry: Entry): ByteBuffer =
    val buffer = ByteBuffer.allocate(Math.toIntExact(encodedSize(entry)))
    buffer.putInt(Magic).put(Version).put(if entry.local then 1.toByte else 0.toByte).putLong(entry.arrival)
    buffer.putInt(entry.tx.length).putInt(entry.networkForm.length)
    buffer.put(entry.tx.toArrayUnsafe()).put(entry.networkForm.toArrayUnsafe())
    buffer.put(digestOf(buffer.array(), buffer.position())).flip()

  private def fixedPart(b: ByteBuffer, fileBytes: Long): Either[String, Fixed] =
    if fileBytes > MaxQueuedBytes then Left("larger than any this store writes")
    else if b.getInt() != Magic then Left("not a blob transaction of this store")
    else if b.get() != Version then Left("written in another version")
    else
      val fixed = Fixed(b.get() == 1, b.getLong(), b.getInt(), b.getInt())
      val sizes = FixedBytes.toLong + fixed.txBytes + fixed.formBytes + DigestBytes
      Either.cond(fixed.txBytes >= 0 && fixed.formBytes >= 0 && sizes == fileBytes, fixed, "not whole")

  private def take(channel: FileChannel, from: Long, bytes: Int): Either[String, ByteBuffer] =
    if from + bytes > channel.size() then Left("not whole")
    else
      val buffer = ByteBuffer.allocate(bytes)
      var at = from
      while buffer.hasRemaining do
        val n = channel.read(buffer, at)
        if n < 0 then throw new IOException("the file got shorter while it was read")
        at += n
      Right(buffer.flip())

  private def digestOf(bytes: Array[Byte], length: Int): Array[Byte] =
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(bytes, 0, length)
    digest.digest()

  private def nameOf(hash: ByteString): String = Hex.toHexString(hash.toArray)

  private def isName(name: String): Boolean = name.length == 64 && name.forall("0123456789abcdef".contains(_))
