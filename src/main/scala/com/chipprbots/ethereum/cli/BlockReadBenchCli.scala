package com.chipprbots.ethereum.cli

import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

import org.apache.pekko.util.ByteString

import cats.implicits.*

import scala.collection.immutable.ArraySeq
import scala.util.control.NonFatal

import com.monovore.decline.Command
import com.monovore.decline.Opts

import com.chipprbots.ethereum.db.dataSource.BlockLayoutPrototype
import com.chipprbots.ethereum.db.dataSource.NumberKeyedBlocks
import com.chipprbots.ethereum.db.dataSource.RocksDbConfig
import com.chipprbots.ethereum.db.dataSource.RocksDbDataSource
import com.chipprbots.ethereum.db.storage.*

/** `fukuii cli block-read-bench` (B-1146, prototype, not for merge): how long a STOPPED datadir takes to give bodies
  * and receipts, through the storage classes a node reads them with. The database is opened read-only, so nothing in it
  * changes and no compaction runs beside the reads; its layout switches are the JVM properties the datadir was made
  * with ([[BlockLayoutPrototype]]).
  *
  * Phases, each on a freshly opened database (an empty block cache), bodies and receipts apart:
  *   - `seq`: `--count` consecutive heights from `--from`, one read each: height -> hash (`i`) -> value;
  *   - `scan`: the same heights by range scan, [[ScanChunk]] heights a scan; number-keyed databases only;
  *   - `random`: `--random` heights drawn from 1 to `--random-max`, read as `seq` reads them;
  *   - `hash`: the same draw, by hash alone: the hashes are looked up first, untimed, and the numbers forgotten, so a
  *     number-keyed database pays its `H` read.
  *
  * `disk` is what the process read from the block device during the reads (`/proc/self/io`): 0 when the operating
  * system's page cache had it all. The tool does not empty that cache.
  */
object BlockReadBenchCli:

  val CommandName: String = "block-read-bench"
  private val ScanChunk = 256L
  private val Phases = List("seq", "scan", "random", "hash")

  final private case class Args(
      datadir: String,
      from: Long,
      count: Int,
      random: Int,
      randomMax: Option[Long],
      seed: Long,
      cacheMb: Int,
      phases: String,
      numberKeyed: Boolean = false
  )

  private val command: Command[Args] = Command(CommandName, "Time reads of bodies and receipts (B-1146 prototype).")(
    (
      Opts.option[String]("datadir", "The stopped node's data directory (the one holding rocksdb/)."),
      Opts.option[Long]("from", "The first height of the consecutive reads."),
      Opts.option[Int]("count", "How many consecutive heights.").withDefault(10000),
      Opts.option[Int]("random", "How many random heights.").withDefault(10000),
      Opts.option[Long]("random-max", "The highest random height; default: the best block.").orNone,
      Opts.option[Long]("seed", "The seed of the random heights.").withDefault(1146L),
      Opts.option[Int]("cache-mb", "RocksDB's block cache.").withDefault(256),
      Opts.option[String]("phases", s"Comma-separated, of ${Phases.mkString(",")}.").withDefault(Phases.mkString(","))
    ).mapN(Args(_, _, _, _, _, _, _, _))
  )

  private def config(dir: Path, args: Args): RocksDbConfig = new RocksDbConfig:
    override val createIfMissing: Boolean = false
    override val paranoidChecks: Boolean = true
    override val path: String = dir.toAbsolutePath.toString
    override val maxThreads: Int = 1
    override val maxOpenFiles: Int = 512
    override val verifyChecksums: Boolean = true
    override val levelCompaction: Boolean = true
    override val blockSize: Long = 16384
    override val blockCacheSize: Long = args.cacheMb.toLong * 1024 * 1024
    override val dbWriteBufferSize: Long = 1024L * 1024
    override def readOnly: Boolean = true
    override def numberKeyedBlocks: Boolean = args.numberKeyed

  /** `numberKeyed` is the JVM property; a test names it instead, as the property is the whole JVM's. */
  def main(
      arguments: Seq[String],
      out: PrintStream,
      err: PrintStream,
      numberKeyed: => Boolean = BlockLayoutPrototype.numberKeyed
  ): Int =
    command.parse(arguments).map(_.copy(numberKeyed = numberKeyed)) match
      case Left(help) =>
        err.println(help.toString)
        2
      case Right(args) =>
        val phases = args.phases.split(',').toList
        val dir = Paths.get(args.datadir, "rocksdb")
        if !phases.forall(Phases.contains) || args.from < 0 || args.count < 1 || args.random < 1 then
          err.println(s"$CommandName: --phases takes ${Phases.mkString(",")}; the numbers must be positive")
          2
        else if !Files.isRegularFile(dir.resolve("CURRENT")) then
          err.println(s"$CommandName: there is no RocksDB at $dir")
          78
        else
          try
            describe(args, dir, out)
            phases.foreach(run(_, args, dir, out))
            0
          catch
            case NonFatal(e) =>
              err.println(s"$CommandName: failed: $e")
              1

  private def opened[A](args: Args, dir: Path)(body: RocksDbDataSource => A): A =
    val source = RocksDbDataSource(config(dir, args), Namespaces.nsSeq)
    try body(source)
    finally source.close()

  private def describe(args: Args, dir: Path, out: PrintStream): Unit = opened(args, dir) { source =>
    out.println(
      s"datadir=${args.datadir} number-keyed=${source.blocksAreNumberKeyed} tuning=${BlockLayoutPrototype.tuning} " +
        s"best=${new AppStateStorage(source).getBestBlockNumber()} cache=${args.cacheMb}MiB"
    )
    val families = "hbrwil".map(name => ArraySeq(name.toByte): IndexedSeq[Byte]) ++
      Option.when(source.blocksAreNumberKeyed)(BlockLayoutPrototype.NumberByHashNamespace)
    families.foreach { family =>
      val (sst, blob) = source.familyBytes(family)
      out.println(s"family=${family.head.toChar} sst-bytes=$sst blob-bytes=$blob")
    }
  }

  private def run(phase: String, args: Args, dir: Path, out: PrintStream): Unit =
    // Bodies and receipts each on their own open, so neither finds the index blocks the other read.
    opened(args, dir)(source => measure(phase, "bodies", args, source, new BlockBodiesStorage(source), out))
    opened(args, dir)(source => measure(phase, "receipts", args, source, new ReceiptStorage(source), out))

  private def measure[V](
      phase: String,
      what: String,
      args: Args,
      source: RocksDbDataSource,
      storage: TransactionalKeyValueStorage[ByteString, V],
      out: PrintStream
  ): Unit =
    val index = new BlockNumberMappingStorage(source)
    def consecutive = Iterator.range(0, args.count).map(args.from + _)
    def drawn =
      val max = args.randomMax.getOrElse(new AppStateStorage(source).getBestBlockNumber().toLong).max(1)
      val random = new scala.util.Random(args.seed)
      Vector.fill(args.random)(1L + random.nextLong(max))
    def byHeight(height: Long): Seq[V] = index.get(BigInt(height)).flatMap(storage.get).toSeq
    phase match
      case "seq"    => report(consecutive)(byHeight)
      case "random" => report(drawn.iterator)(byHeight)
      case "hash" =>
        val hashes = drawn.flatMap(height => index.get(BigInt(height)))
        source.forgetBlockNumbers()
        report(hashes.iterator)(storage.get(_).toSeq)
      case "scan" if source.blocksAreNumberKeyed =>
        val end = args.from + args.count
        report(Iterator.iterate(args.from)(_ + ScanChunk).takeWhile(_ < end)) { first =>
          source
            .scanRange(
              storage.namespace,
              NumberKeyedBlocks.firstKeyAt(first),
              NumberKeyedBlocks.firstKeyAt((first + ScanChunk).min(end))
            )
            .map((_, value) => storage.valueDeserializer(ArraySeq.unsafeWrapArray(value)))
            .toSeq
        }
      case _ => out.println(s"phase=$phase what=$what skipped: the database is not number-keyed")

    // Only `read` is timed; a value's stored size is had by encoding it again, outside the clock.
    def report[K](keys: Iterator[K])(read: K => Seq[V]): Unit =
      var (nanos, asked, found, bytes, disk) = (0L, 0L, 0L, 0L, 0L)
      keys.grouped(256).foreach { group =>
        val diskBefore = diskBytes()
        val started = System.nanoTime()
        val values = group.flatMap(read)
        nanos += System.nanoTime() - started
        disk += diskBytes() - diskBefore
        asked += group.size
        found += values.size
        values.foreach(value => bytes += storage.valueSerializer(value).size)
      }
      val ms = nanos / 1000000.0
      out.println(
        f"phase=$phase what=$what reads=$asked found=$found ms=$ms%.1f us-per-block=${ms * 1000 / found.max(1)}%.2f " +
          f"value-bytes=$bytes disk-bytes=$disk"
      )

  /** Bytes this process had fetched from the storage layer; 0 where the kernel does not say. */
  private def diskBytes(): Long =
    try
      Files
        .readString(Paths.get("/proc/self/io"))
        .linesIterator
        .collectFirst { case s"read_bytes: $n" => n.trim.toLong }
        .getOrElse(0L)
    catch case _: java.io.IOException => 0L
