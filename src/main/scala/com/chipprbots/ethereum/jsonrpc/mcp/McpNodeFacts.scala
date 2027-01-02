package com.chipprbots.ethereum.jsonrpc.mcp

import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import cats.effect.Deferred
import cats.effect.IO

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try
import scala.util.Using

import com.chipprbots.ethereum.consensus.engine.EngineCall
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.network.PeerChurnStats

/** The DAG the built-in miner is building or holds. It keeps one, for one epoch. */
final case class DagFacts(epoch: Long, ready: Boolean, phase: String, percent: Int)

/** The node's own miner and what others mine through it.
  *
  * @param enabled
  *   `mining-enabled` in the configuration
  * @param builtIn
  *   the node runs a built-in miner; None where the node's mining is not Ethash
  * @param coinbase
  *   the address work is made for; none where it is not set, and then no work is given out
  * @param externalAt
  *   when an external miner last asked for work or handed some in, over JSON-RPC
  * @param activeFor
  *   how long that counts as mining (`miner-active-timeout`)
  * @param hashRates
  *   the hash rates miners reported themselves within `activeFor`, the built-in one's included
  */
final case class MiningFacts(
    enabled: Boolean,
    builtIn: Boolean,
    builtInRunning: Boolean,
    coinbase: Option[Address],
    externalAt: Option[Instant],
    activeFor: FiniteDuration,
    hashRates: List[BigInt],
    blocksFound: Long,
    lastFoundAt: Option[Instant],
    staleSolutions: Long,
    dag: Option[DagFacts]
)

/** One RPC listener as configured, and what its server last said. `address` is None for the IPC socket.
  *
  * @param loopback
  *   whether only this host reaches it, as it does the IPC socket
  * @param servesMcp
  *   whether it can serve these tools to somebody ([[McpServing]])
  */
final case class TransportFacts(
    name: String,
    enabled: Boolean,
    address: Option[String],
    tls: Boolean,
    namespaces: Seq[String],
    state: String,
    loopback: Boolean,
    servesMcp: Boolean,
    auth: Option[String] = None
)

/** The peer limits of the configuration. */
final case class PeerLimits(minOutgoing: Int, maxOutgoing: Int, maxIncoming: Int, maxPending: Int)

/** What the network layer counted of late.
  *
  * @param churn
  *   connections made and closed, by reason, over the last one to two minutes
  * @param tcpFailed
  *   dials whose TCP connection failed, in the current minute; so with the next two
  */
final case class PeerTrouble(churn: PeerChurnStats.Snapshot, tcpFailed: Int, authFailed: Int, authTimedOut: Int)

/** What peer discovery holds: the nodes it knows, and the addresses blacklisted now. */
final case class DiscoveryFacts(knownNodes: Long, blacklisted: Long)

/** An archive node: why it waits for its operator with work on its chain stopped (`ArchiveHolds.reason`), where it
  * does.
  */
final case class ArchiveFacts(hold: Option[String])

/** The space of the datadir's file system, in bytes. */
final case class DiskFacts(total: Long, free: Long)

/** The DAG files of the built-in miner and of the stratum service: how many, and their bytes in all. */
final case class DagFiles(count: Int, bytes: Long)

/** Memory in bytes: what the process holds of it, native libraries and the DAG's mapped pages included, and the host's
  * in all and still available. None where the system does not say.
  */
final case class MemoryFacts(resident: Option[Long], hostTotal: Option[Long], hostAvailable: Option[Long])

/** The facts about this process that the MCP tools show and that are not the chain's (B-1279), each read when asked for
  * and none of them changed by it. Nothing here holds a key, a path, a JVM argument, an environment variable or a
  * configured secret: whoever can reach the RPC port can read all of it.
  *
  * @param network
  *   the name the configuration gives the chain
  * @param p2pBind
  *   the address the configuration binds the peer-to-peer listener to
  * @param archive
  *   whether an archive waits for its operator; None on a node that is no archive, which never does
  */
final case class McpNodeFacts(
    mining: () => Option[MiningFacts] = () => None,
    transports: () => Seq[TransportFacts] = () => Nil,
    crypto: () => Seq[String] = () => Nil,
    disk: IO[DiskFacts] = McpNodeFacts.notRead,
    databaseBytes: IO[Option[Long]] = IO.none,
    dagFiles: IO[Option[DagFiles]] = IO.none,
    memory: IO[MemoryFacts] = McpNodeFacts.memoryOf(Path.of("/proc")),
    network: Option[String] = None,
    p2pBind: Option[InetSocketAddress] = None,
    peerLimits: Option[PeerLimits] = None,
    peerTrouble: () => Option[PeerTrouble] = () => None,
    discovery: () => Option[DiscoveryFacts] = () => None,
    lastForkchoice: () => Option[EngineCall] = () => None,
    activity: Option[ChainActivity] = None,
    logs: Option[RecentLogs] = None,
    checkpoints: () => Checkpoints = () => Checkpoints(),
    archive: () => Option[ArchiveFacts] = () => None
):
  /** Whether these tools reach other hosts: they are then not told where the node's listeners are bound. */
  def servedBeyondHost: Boolean = transports().exists(t => t.servesMcp && !t.loopback)

object McpNodeFacts:

  /** For a server that is given none. */
  val Off: McpNodeFacts = McpNodeFacts()

  private def notRead[A]: IO[A] = IO.raiseError(new McpToolError(McpErrorCode.NotServed, "not known"))

  /** `read`, on a blocking thread and given up on after `deadline`. A file system that hangs holds the thread for as
    * long as it hangs (B-192), so there is one read at a time: a caller that comes while one is out waits for that one,
    * for no longer than its own `deadline`.
    */
  def bounded[A](what: String, deadline: FiniteDuration = 2.seconds)(read: => A): IO[A] =
    val out = new AtomicReference[Option[Deferred[IO, Either[Throwable, A]]]](None)
    // the read runs on when its callers have given up, and only its own end lets the next one start
    def run(mine: Deferred[IO, Either[Throwable, A]]): IO[Unit] =
      IO.blocking(read).guarantee(IO(out.set(None))).attempt.flatMap(mine.complete).start.void
    IO.uncancelable { _ =>
      IO.deferred[Either[Throwable, A]].flatMap { mine =>
        IO(out.updateAndGet(_.orElse(Some(mine)))).flatMap { current =>
          val shared = current.getOrElse(mine)
          IO.whenA(shared eq mine)(run(mine)).as(shared)
        }
      }
    }.flatMap(_.get.rethrow)
      .timeoutTo(
        deadline,
        IO.raiseError(new McpToolError(McpErrorCode.Timeout, s"$what did not answer within ${deadline.toSeconds} s"))
      )

  /** The memory figures of a Linux `/proc`; elsewhere there are none. */
  def memoryOf(proc: Path): IO[MemoryFacts] = IO.blocking {
    // `VmRSS:    123456 kB`
    def figures(file: Path): Map[String, Long] =
      Try(Files.readAllLines(file).asScala.toVector)
        .getOrElse(Vector.empty)
        .collect { case Figure(name, kib) => name -> kib.toLong * 1024 }
        .toMap
    val host = figures(proc.resolve("meminfo"))
    MemoryFacts(
      figures(proc.resolve("self").resolve("status")).get("VmRSS"),
      host.get("MemTotal"),
      host.get("MemAvailable")
    )
  }

  private val Figure = "([A-Za-z]+):\\s+([0-9]{1,15}) kB".r

  /** The DAG files in `directories`, those being made included; a directory that is not there holds none. */
  def dagFilesOf(directories: => Seq[Path]): IO[Option[DagFiles]] =
    bounded("the file system") {
      val sizes = directories.distinct.filter(Files.isDirectory(_)).flatMap { directory =>
        Using
          .resource(Files.newDirectoryStream(directory, "full-R*"))(_.asScala.toVector)
          .flatMap(file => Try(Files.size(file)).toOption)
      }
      Option(DagFiles(sizes.size, sizes.sum))
    }.adaptError { case _: java.io.IOException =>
      new McpToolError(McpErrorCode.Internal, "the DAG directory could not be read")
    }

  def diskOf(datadir: Path): IO[DiskFacts] =
    bounded("the file system") {
      val store = Files.getFileStore(datadir)
      DiskFacts(total = store.getTotalSpace, free = store.getUsableSpace)
    }.adaptError { case _: java.io.IOException =>
      // its message is the path
      new McpToolError(McpErrorCode.Internal, "the file system could not be read")
    }
