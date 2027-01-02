package com.chipprbots.ethereum.nodebuilder

import java.nio.file.Paths

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.adapter.*

import scala.concurrent.Await
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success
import scala.util.Try
import scala.util.control.NonFatal

import com.chipprbots.ethereum.blockchain.data.ChainExporter
import com.chipprbots.ethereum.blockchain.data.ChainFile
import com.chipprbots.ethereum.blockchain.sync.PathLiveSync
import com.chipprbots.ethereum.db.dataSource.WriteBackDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.StateLayoutGuard
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.network.discovery.PeerDiscoveryManager
import com.chipprbots.ethereum.utils.FenceState
import com.chipprbots.ethereum.utils.InstanceConfig
import com.chipprbots.ethereum.utils.LazyLogger

/** Offline chain export and import against the node's own database, with the node stopped — go-ethereum's `geth export`
  * and `geth import` (cmd/geth/chaincmd.go).
  *
  * {{{
  *   fukuii <network> export <file> [<first> [<last>]]   # default 0..head; `.gz` gzips
  *   fukuii <network> import <file> [<file> ...]         # stops at the first invalid block
  * }}}
  *
  * The files are [[com.chipprbots.ethereum.blockchain.data.ChainFile]]s: interchangeable with geth's. What runs: the
  * database, genesis loading, validation and execution, and the actor system a [[StdNode]] builds on construction (with
  * the idle blockchain-host, network-peer-manager and pending-transaction actors it spawns; the peer manager and the
  * discovery manager are inert stand-ins, B-620). What does not: no port is bound and no connection made — no P2P
  * server, discovery, peer dialling, JSON-RPC, Engine API, sync or mining. If a node is running on the same datadir,
  * RocksDB's lock makes the command fail at once, saying so.
  */
object ChainTool extends LazyLogger:

  val Export = "export"
  val Import = "import"

  val Commands: Set[String] = Set(Export, Import)

  def isCommand(arg: String): Boolean = Commands.contains(arg)

  /** Runs `args` (`export ...` or `import ...`) and returns the process exit code.
    *
    * @param lowSpace
    *   raised when the disk is nearly full (B-1358): an import stops before its next block
    */
  def run(args: Seq[String], instanceConfig: InstanceConfig, lowSpace: FenceState = FenceState.Never): Int =
    args.toList match
      case Export :: file :: rest =>
        parseRange(rest) match
          case Left(err) => usage(err)
          case Right((first, last)) =>
            withNode(instanceConfig) { node =>
              val to = last.getOrElse(node.blockchainReader.getBestBlockNumber)
              ChainExporter.exportChain(node.blockchainReader, Paths.get(file), first.getOrElse(BigInt(0)), to) match
                case Right(_)  => 0
                case Left(err) => log.error(err); 1
            }
      case Import :: files if files.nonEmpty =>
        withNode(instanceConfig, lowSpace) { node =>
          given com.chipprbots.ethereum.utils.BlockchainConfig = node.blockchainConfig
          // A fresh datadir has no genesis yet; an initialised one is checked against the configured genesis.
          node.genesisDataLoader.loadGenesisData()
          sayBuffer(node)
          val recordsFrom = recordsNeededFrom(node, files)
          val appState = node.storagesInstance.storages.appStateStorage
          val headBefore = appState.getBestBlockNumber()
          val exit = files.iterator
            .map { file =>
              // Flushed before the file is said to be imported; a flush that fails ends the tool with an error.
              WriteBackDataSource.buffered(node.storagesInstance.dataSource)(
                node.chainImporter.importChainFileStrict(file, recordsFrom)
              ) match
                case Right(summary) =>
                  log.info(s"Imported $file: ${summary.imported} imported, ${summary.skipped} already present")
                  0
                case Left(failure) =>
                  log.error(s"Import of $file failed: ${failure.describe}")
                  1
            }
            .find(_ != 0)
            .getOrElse(0)
          addedNothing(headBefore, appState.getBestBlockNumber(), appState.getStateImportIncomplete().isDefined)
            .foreach(log.warn(_))
          exit
        }
      case _ => usage("expected `export <file> [<first> [<last>]]` or `import <file> [<file> ...]`")

  /** Whether the import's writes are buffered, and from what on a block is durable (B-1128): the progress lines count
    * blocks imported, and with a buffer a block is on disk only once a flush has written it.
    */
  private def sayBuffer(node: ChainToolNode): Unit =
    node.storagesInstance.dataSource match
      case buffer: WriteBackDataSource =>
        val appState = WriteBackDataSource.rocksDb(buffer).map(new AppStateStorage(_))
        buffer.durableMark = () => appState.fold("")(state => s"Durable to block ${state.getBestBlockNumber()}.")
        log.info(
          s"Chain import: write-back buffer on (fukuii.db.write-back-buffer), ${buffer.budgetBytes / (1024 * 1024)} " +
            s"MiB or ${buffer.maxAgeOf.toSeconds} s a flush. A block is durable once a flush has written it: a crash " +
            "costs the blocks after the last \"Durable to block\" line, which an import of the file again takes."
        )
      case _ => log.info("Chain import: write-back buffer off; every block is written as it is imported")

  /** The height from which the import of `files` writes changeset records (B-1145): a block that will be below the
    * retention floor when the import ends is out of every reorganisation's reach. `None` writes them all: on the hash
    * layout, which has none; when it is switched off; and when the files do not say where they end.
    */
  private[nodebuilder] def recordsNeededFrom(node: ChainToolNode, files: Seq[String]): Option[BigInt] =
    node.storagesInstance.storages.pathStateStorage.flatMap { state =>
      def every(why: String): Option[BigInt] =
        log.info(s"Chain import: a changeset (undo) record is written for every block: $why")
        None
      if !com.chipprbots.ethereum.db.storage.pathstate.StateConfig(node.instanceConfig.config).chainImport.skipRecords
      then every("fukuii.state.import.skip-changeset-records = false")
      else if state.importRecordsFrom(0).isEmpty then every("this state keeps them all")
      else
        log.info("Chain import: reading the files through for their last block")
        ChainFile.lastBlockNumber(files) match
          case Left(why) => every(s"the last block of the import is not known ($why)")
          case Right(last) =>
            val from = state.importRecordsFrom(last)
            from.foreach { floor =>
              log.info(
                s"Chain import: the last block is $last. Changeset (undo) records are written from block $floor on; " +
                  "the blocks below it are out of reach of a reorganisation once the import has finished"
              )
            }
            from
    }

  /** What an import that added no block says on a datadir whose import is unfinished (B-1145): running it again cannot
    * finish it. The mark stays, and [[ChainToolNode]] names the ways out as it closes.
    */
  private[nodebuilder] def addedNothing(headBefore: BigInt, head: BigInt, unfinished: Boolean): Option[String] =
    Option.when(unfinished && head <= headBefore)(
      s"This import added no block: the head is block $head, as before. The import of this data directory stays " +
        s"unfinished, and files that end at or below block $head, or whose next block is refused, will not finish it: " +
        "it takes a file that adds blocks above the head."
    )

  private def parseRange(rest: List[String]): Either[String, (Option[BigInt], Option[BigInt])] =
    def num(s: String): Either[String, BigInt] =
      val parsed =
        if s.startsWith("0x") || s.startsWith("0X") then Try(BigInt(s.drop(2), 16)) else Try(BigInt(s))
      parsed.toOption.filter(_ >= 0).toRight(s"not a block number: $s")
    rest match
      case Nil           => Right((None, None))
      case f :: Nil      => num(f).map(n => (Some(n), None))
      case f :: l :: Nil => for a <- num(f); b <- num(l) yield (Some(a), Some(b))
      case _             => Left("too many arguments")

  private def usage(problem: String): Int =
    log.error(
      s"$problem\nUsage:\n" +
        "  fukuii <network> export <file> [<first> [<last>]]   write blocks first..last (default 0..head); .gz compresses\n" +
        "  fukuii <network> import <file> [<file> ...]         import, validating every block; stops at the first error"
    )
    2

  private def withNode(instanceConfig: InstanceConfig, lowSpace: FenceState = FenceState.Never)(
      f: ChainToolNode => Int
  ): Int =
    val datadir = Try(instanceConfig.config.getString("datadir")).getOrElse("<datadir>")
    var node: Option[ChainToolNode] = None
    try
      node = Some(new ChainToolNode(instanceConfig, lowSpace))
      f(node.get)
    catch
      // a data directory of the hash state layout (spec 018 C8a): its message says what to do, so no stack trace
      case NonFatal(e) if layoutRefusal(e).isDefined =>
        log.error(layoutRefusal(e).get.why)
        1
      case NonFatal(e) if causes(e).exists(isLockError) =>
        log.error(
          s"Cannot open the database in $datadir: it is locked. Is a fukuii node running on $datadir? " +
            "Stop it first; export and import need the node stopped."
        )
        1
      case NonFatal(e) =>
        log.error(s"Chain tool failed: ${e.getClass.getSimpleName}: ${e.getMessage}", e)
        1
    finally node.foreach(_.shutdown())

  private def causes(e: Throwable): Iterator[Throwable] =
    Iterator.iterate(e)(_.getCause).takeWhile(_ != null).take(16)

  /** RocksDB's "While lock file: <dir>/LOCK: Resource temporarily unavailable" — another process holds the database. */
  /** The state layout guard's refusal, if `e` is one or was caused by one (it can come wrapped from the node's build).
    */
  private[nodebuilder] def layoutRefusal(e: Throwable): Option[StateLayoutGuard.Refused] =
    causes(e).collectFirst { case r: StateLayoutGuard.Refused => r }

  private[nodebuilder] def isLockError(t: Throwable): Boolean =
    t.isInstanceOf[org.rocksdb.RocksDBException] && Option(t.getMessage).exists(_.contains("lock file"))

  /** How long the tool waits for its idle actors to stop before it closes the database anyway. */
  private[nodebuilder] val ActorSystemWait: FiniteDuration = 30.seconds

  /** A [[StdNode]] whose services are never started: only storage, genesis loading, validation and execution are
    * touched. Every way out of it, [[shutdown]], the JVM hook's [[shutdownOnExit]] and the store-failure exit's
    * [[stopForExit]], runs [[close]] and nothing else: the actor system the node built on construction is stopped, and
    * then the database is closed.
    *
    * None of them may reach [[StdNode]]'s own stop (B-620): its steps are a running node's (discovery, the Engine API,
    * the IPC server, the actor system, a database close with no budget). After an export on v0.13.30 that stop ran from
    * the JVM hook, because B-426 moved the hook from `shutdown` to `shutdownOnExit` and this class did not override it,
    * and it ran once the tool had closed the database: discovery logged errors on the closed RocksDB, the actor system,
    * the IPC server and the second database close overran or failed, and the exit took 123 s.
    */
  private[nodebuilder] class ChainToolNode(config: InstanceConfig, lowSpace: FenceState = FenceState.Never)
      extends StdNode(config):
    override protected def chainImportFence: FenceState = lowSpace

    // StdNode's strict `blockchainHost` reaches the peer manager, and the peer manager the discovery manager, so a
    // StdNode spawns both as it is constructed, the tool included (B-620): discovery then reads the known-nodes store
    // and holds the means to start UDP discovery and the DNS walk, and the peer manager those to dial. Only
    // `StdNode.start()` sets them going, and the tool never calls it; it gets actors that ignore every message instead,
    // so nothing network-facing exists in it at all.
    override lazy val peerDiscoveryManagerTyped: ActorRef[PeerDiscoveryManager.Command] =
      classicSystem.spawn(Behaviors.ignore[PeerDiscoveryManager.Command], ChainToolNode.NoDiscovery)
    override lazy val peerManager: ActorRef[PeerManagerActor.Command] =
      classicSystem.spawn(Behaviors.ignore[PeerManagerActor.Command], ChainToolNode.NoPeerManager)

    // The import's writes go through the write-back buffer (B-1128); [[close]] closes the data source, which flushes it.
    override protected def writesMayBeBuffered: Boolean = true

    @volatile private var closed = false
    @volatile private var closedCleanly = false

    override def shutdown: () => Unit = () => close()
    override def shutdownOnExit(): Unit = close()
    override def stopForExit(): Boolean =
      close()
      closedCleanly

    /** Stops the actor system, then closes the database; once, whichever caller comes first. */
    private[nodebuilder] def close(): Unit =
      synchronized {
        if !closed then
          closed = true
          sayUnfinishedImport()
          val actorsStopped = Try(Await.ready(classicSystem.terminate(), ActorSystemWait)) match
            case Success(_) => true
            case Failure(e) =>
              log.warn(s"The actor system did not stop within $ActorSystemWait; closing the database anyway", e)
              false
          val dbClosed = Try(storagesInstance.dataSource.close()) match
            case Success(_) => true
            case Failure(e) =>
              log.warn("Error closing the database", e)
              false
          closedCleanly = actorsStopped && dbClosed
      }

    /** On every way out, the interrupt's too: what an import that has not finished leaves (B-1145). */
    private def sayUnfinishedImport(): Unit =
      // as the node will say it: with the key that starts it all the same
      try
        PathLiveSync
          .unfinishedImportRefusal(storagesInstance.storages.appStateStorage, accepted = false)
          .foreach(log.warn(_))
      catch case NonFatal(e) => log.warn("Whether a chain import is unfinished could not be read", e)

  private[nodebuilder] object ChainToolNode:
    /** The names of the inert stand-ins for the discovery manager and the peer manager. */
    val NoDiscovery = "chain-tool-no-discovery"
    val NoPeerManager = "chain-tool-no-peer-manager"
