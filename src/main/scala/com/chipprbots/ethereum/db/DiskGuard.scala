package com.chipprbots.ethereum.db

import java.nio.file.Files
import java.nio.file.Path

import scala.concurrent.duration.*
import scala.util.control.NonFatal

import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigException

import com.chipprbots.ethereum.db.DiskGuard.*
import com.chipprbots.ethereum.utils.LazyLogger

/** Watches the free space of the file systems the node writes to: it warns while there is time, and stops the node
  * before a disk is full (B-1358, go-ethereum's `--datadir.minfreedisk`).
  *
  * For a file system that holds data, with the limit L (`fukuii.db.min-free-disk`):
  *   - below [[WarnMultiple]] x L: `[LOW-DISK]`, repeated every [[RepeatEvery]];
  *   - below L, on [[Looks]] looks in a row, [[NearInterval]] apart: the node stops (`[LOW-DISK-STOP]`, exit
  *     [[ExitCode]]). One reading does not stop it: free space dips while RocksDB compacts;
  *   - below the hard floor, L / [[HardFloorDivisor]], it stops on the first reading: waiting would cost the clean
  *     stop;
  *   - except that a file system which was below L at the first look (a node that was already that full when it was
  *     upgraded or restarted) stops only below the floor, L / [[FloorDivisor]], until it has had [[ArmMultiple]] x L
  *     free: a file system that only just gets back over L is not held to L. The floor is never lowered, and a node
  *     does not start below it ([[refusalAtStart]]), so restarts cannot walk the disk down to full.
  *
  * A log folder on a file system of its own is only warned about, below the floor: a full one loses log lines, not
  * data. A file system whose free space cannot be read is said once and left out.
  *
  * [[check]] is one look; [[start]] runs it on a thread of its own, every [[CalmInterval]], or every [[NearInterval]]
  * once a data file system is in the warning band. A warning ends only a tenth above where it began, so free space that
  * hovers at a threshold is not said again and again.
  *
  * @param limit
  *   L, in bytes; above 0 (0 in the configuration switches the guard off, and no guard is made)
  * @param stop
  *   stops the node; called once, with what it stops for
  */
final class DiskGuard(
    limit: Long,
    dirs: Dirs,
    read: Path => Reading,
    nanoTime: () => Long,
    stop: String => Unit,
    report: (Level, String) => Unit,
    sleep: FiniteDuration => Unit = pause => Thread.sleep(pause.toMillis)
):

  private val warnBelow: Long = warnThreshold(limit)
  private val floor: Long = floorOf(limit)
  private val hardFloor: Long = limit / HardFloorDivisor

  // Read and written by the watching thread only.
  private var seen: Set[Any] = Set.empty // data file systems looked at since the start
  private var armed: Set[Any] = Set.empty // data file systems held to the limit, not the floor
  private var low: Map[Any, Int] = Map.empty // looks in a row below the line that stops
  private var warnedAt: Map[Any, Long] = Map.empty // when a file system was last warned about
  private var unreadable: Set[Path] = Set.empty
  private var stopped = false

  /** The lowest free space of the data file systems at the last look and when that was; None when none could be read.
    */
  @volatile private var lowest: Option[(Long, Long)] = None

  /** For the metric: None also once the last look is older than [[StaleAfter]] (the thread died, or a read hangs). */
  def lowestDataFree: Option[Long] =
    lowest.collect { case (free, at) if nanoTime() - at <= StaleAfter.toNanos => free }

  /** Looks once; how long until the next look. */
  def check(): FiniteDuration =
    if stopped then CalmInterval
    else
      val data = readAll(dirs.data)
      val dataIds = data.map(_._2.id).toSet
      val least = data.map(_._2.free).minOption
      lowest = least.map(_ -> nanoTime())
      data.foreach((dir, volume) => if !stopped then judgeData(dir, volume))
      readAll(dirs.logs).filterNot(entry => dataIds(entry._2.id)).foreach(judgeLogs)
      if least.exists(_ < warnBelow) then NearInterval else CalmInterval

  /** One reading for each file system: two folders on one are looked at once. */
  private def readAll(paths: Seq[Path]): Seq[(Path, Volume)] =
    paths
      .flatMap { dir =>
        read(dir) match
          case volume: Volume => Some(dir -> volume)
          case Unreadable(why) =>
            if !unreadable(dir) then
              unreadable += dir
              report(
                Level.Warn,
                s"[LOW-DISK] The free space of $dir cannot be read ($why): the node goes on, and is not stopped for " +
                  "what cannot be read"
              )
            None
      }
      .distinctBy(_._2.id)

  private def judgeData(dir: Path, volume: Volume): Unit =
    import volume.{free, id}
    if free >= limit && !seen(id) || free / ArmMultiple >= limit then armed += id
    seen += id
    val stopBelow = if armed(id) then limit else floor
    val looks = if free < stopBelow then low.getOrElse(id, 0) + 1 else 0
    low = low.updated(id, looks)
    if looks >= Looks || free < hardFloor then
      stopped = true
      val why = s"${size(free)} free on the file system of $dir, below ${size(stopBelow)}"
      report(
        Level.Error,
        s"[LOW-DISK-STOP] $why: the node stops now, before the disk is full, and exits $ExitCode. Free space, then " +
          "start it again (fukuii.db.min-free-disk)"
      )
      stop(why)
    else if free < warnBelow then
      // Below the limit and running on: at ERROR, so that it shows also under a logback.xml of an earlier release.
      if free < limit && !armed(id) then
        warn(
          id,
          s"[LOW-DISK] ${size(free)} free on the file system of $dir, already below fukuii.db.min-free-disk " +
            s"(${size(limit)}) when the node started: free space now. The node runs on, and stops below ${size(floor)}",
          Level.Error
        )
      else
        warn(
          id,
          s"[LOW-DISK] ${size(free)} free on the file system of $dir: the node stops below ${size(stopBelow)} " +
            "(fukuii.db.min-free-disk). Free space or move the data to a larger disk"
        )
    else if free >= withMargin(warnBelow) then
      recovered(id, s"[LOW-DISK] ${size(free)} free again on the file system of $dir")

  private def judgeLogs(dir: Path, volume: Volume): Unit =
    if volume.free < floor then
      warn(
        volume.id,
        s"[LOW-DISK] ${size(volume.free)} free on the file system of the log folder $dir: log lines will be lost when " +
          "it is full. The node is not stopped for it"
      )
    else if volume.free >= withMargin(floor) then
      recovered(volume.id, s"[LOW-DISK] ${size(volume.free)} free again on the file system of the log folder $dir")

  private def warn(id: Any, text: String, level: Level = Level.Warn): Unit =
    val now = nanoTime()
    if warnedAt.get(id).forall(last => now - last >= RepeatEvery.toNanos) then
      warnedAt = warnedAt.updated(id, now)
      report(level, text)

  private def recovered(id: Any, text: String): Unit =
    if warnedAt.contains(id) then
      warnedAt -= id
      report(Level.Info, text)

  /** Looks on a daemon thread until the node is told to stop. A look that fails is logged, and the next one runs; an
    * error that ends the thread is logged too, and the metric goes stale ([[lowestDataFree]]).
    */
  def start(): Thread =
    val thread = new Thread(
      () =>
        try
          while !stopped do
            val pause =
              try check()
              catch
                case NonFatal(e) =>
                  report(Level.Warn, s"[LOW-DISK] The look at the free space failed: $e")
                  CalmInterval
            if !stopped then sleep(pause)
        catch
          case e: Throwable =>
            lowest = None
            report(Level.Error, s"[LOW-DISK] The watch of the free space ended: $e. The disk is no longer guarded")
      ,
      "disk-guard"
    )
    thread.setDaemon(true)
    thread.start()
    thread

object DiskGuard extends LazyLogger:

  /** The exit status of a stop, or a refused start, for lack of disk space: sysexits(3) `EX_IOERR`. A service manager
    * should not restart on it (`RestartPreventExitStatus`).
    */
  val ExitCode: Int = 74

  /** The key, under `fukuii`. */
  val Key: String = "db.min-free-disk"

  val WarnMultiple: Int = 5
  val FloorDivisor: Int = 4
  val HardFloorDivisor: Int = 8
  val ArmMultiple: Int = 2
  val Looks: Int = 3
  val StaleAfter: FiniteDuration = 1.minute

  /** A limit above 0 and under this is refused: most likely a number meant in MiB or GiB, which is read as bytes. */
  val SmallestLimit: Long = 64L << 20
  val CalmInterval: FiniteDuration = 10.seconds
  val NearInterval: FiniteDuration = 1.second
  val RepeatEvery: FiniteDuration = 10.minutes

  def warnThreshold(limit: Long): Long = if limit > Long.MaxValue / WarnMultiple then Long.MaxValue
  else limit * WarnMultiple

  def floorOf(limit: Long): Long = limit / FloorDivisor

  private def withMargin(threshold: Long): Long =
    if threshold > Long.MaxValue - threshold / 10 then Long.MaxValue else threshold + threshold / 10

  /** The limit in bytes; None when the guard is off (0). A negative, unreadable or plainly too small value refuses the
    * start.
    */
  def limitFrom(fukuii: TypesafeConfig): Option[Long] =
    val bytes = fukuii.getBytes(Key).longValue
    if bytes < 0 then throw new ConfigException.BadValue(s"fukuii.$Key", s"$bytes bytes is below 0")
    if bytes > 0 && bytes < SmallestLimit then
      throw new ConfigException.BadValue(
        s"fukuii.$Key",
        s"$bytes bytes is too small (a number without a unit is bytes; write for example 2 GiB), or 0 to switch it off"
      )
    Option.when(bytes > 0)(bytes)

  /** @param data
    *   folders whose file system full stops the node
    * @param logs
    *   folders that are only warned about, when on a file system of their own
    */
  final case class Dirs(data: Seq[Path], logs: Seq[Path])

  sealed trait Reading

  /** @param id
    *   the file system: equal for two folders on one
    */
  final case class Volume(id: Any, free: Long) extends Reading
  final case class Unreadable(why: String) extends Reading

  enum Level:
    case Info, Warn, Error

  /** The free space usable by this process on the file system of `dir`, or of its nearest folder that exists. A total
    * of 0 is what a file system that does not say answers with, and is not a full disk.
    */
  def readVolume(dir: Path): Reading =
    try
      Iterator
        .iterate(dir.toAbsolutePath)(_.getParent)
        .takeWhile(_ != null)
        .find(Files.exists(_))
        .fold[Reading](Unreadable("no folder of the path exists")) { existing =>
          val store = Files.getFileStore(existing)
          val free = store.getUsableSpace
          if store.getTotalSpace <= 0 || free < 0 then Unreadable("the file system does not say its size")
          else Volume(store, free)
        }
    catch case NonFatal(e) => Unreadable(e.toString)

  /** Why the node must not start: a data file system below the floor. Said before the database is opened, so a
    * supervisor that restarts the node writes nothing more to the disk.
    */
  def refusalAtStart(limit: Long, dirs: Dirs, read: Path => Reading = readVolume): Option[String] =
    val floor = floorOf(limit)
    dirs.data.iterator
      .map(dir => dir -> read(dir))
      .collectFirst {
        case (dir, Volume(_, free)) if free < floor =>
          s"[LOW-DISK-STOP] ${size(free)} free on the file system of $dir, below ${size(floor)}: the node does not " +
            s"start, and exits $ExitCode. Free space first (fukuii.$Key)"
      }

  def size(bytes: Long): String =
    if bytes >= (1L << 30) then "%.1f GiB".formatLocal(java.util.Locale.ROOT, bytes.toDouble / (1L << 30))
    else s"${bytes >> 20} MiB"

  /** Where the guard's lines go. */
  def logLine(level: Level, text: String): Unit =
    level match
      case Level.Info  => log.info(text)
      case Level.Warn  => log.warn(text)
      case Level.Error => log.error(text)
