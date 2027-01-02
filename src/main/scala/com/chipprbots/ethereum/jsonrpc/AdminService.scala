package com.chipprbots.ethereum.jsonrpc

import java.net.URI
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed
import org.apache.pekko.util.Timeout

import cats.effect.IO

import scala.annotation.unused
import scala.concurrent.duration.FiniteDuration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.blockchain.data.ChainExporter
import com.chipprbots.ethereum.blockchain.data.ChainImporter
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.Timestamp
import com.chipprbots.ethereum.domain.branch.BestBranch
import com.chipprbots.ethereum.jsonrpc.AkkaTaskOps.*
import com.chipprbots.ethereum.network.BlockedIPRegistry
import com.chipprbots.ethereum.network.NodeAllowlist
import com.chipprbots.ethereum.network.PeerManagerActor
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.EtcForkSchedule
import com.chipprbots.ethereum.utils.ForkBlockNumbers
import com.chipprbots.ethereum.utils.Hex
import com.chipprbots.ethereum.utils.Logger
import com.chipprbots.ethereum.utils.NodeStatus
import com.chipprbots.ethereum.utils.ServerStatus

object AdminService:

  /** Besu alignment: protocols.eth sub-object in admin_nodeInfo. Mirrors Besu's EthProtocolStatus: difficulty (hex),
    * genesis hash (0x-prefixed hex), head hash (0x-prefixed hex), network ID.
    */
  case class EthProtocolInfo(
      difficulty: String,
      genesis: String,
      head: String,
      network: Long
  )

  case class AdminNodeInfoRequest()
  case class AdminNodeInfoResponse(
      enode: Option[String],
      id: String,
      ip: Option[String],
      listenAddr: Option[String],
      name: String,
      ports: Map[String, Int],
      protocols: Map[String, EthProtocolInfo],
      activeFork: String
  )

  case class AdminPeersRequest()
  case class AdminPeersResponse(peers: Seq[AdminPeerInfo])

  case class AdminPeerInfo(
      id: String,
      name: String,
      remoteAddress: String,
      inbound: Boolean
  )

  case class AdminAddPeerRequest(enodeUrl: String)
  case class AdminAddPeerResponse(success: Boolean)

  case class AdminRemovePeerRequest(enodeUrl: String)
  case class AdminRemovePeerResponse(success: Boolean)

  /** Besu: AdminChangeLogLevel — params[0]=level (OFF/ERROR/WARN/INFO/DEBUG/TRACE/ALL), params[1]=optional String[]
    * filters (logger names). If no filters: set root logger. Sets each named logger's level via Logback API.
    */
  case class AdminChangeLogLevelRequest(level: String, logFilters: Option[List[String]])
  case class AdminChangeLogLevelResponse()

  case class AdminDatadirRequest()
  case class AdminDatadirResponse(datadir: String)

  case class AdminExportChainRequest(file: String, first: Option[BigInt], last: Option[BigInt])
  case class AdminExportChainResponse(success: Boolean)

  case class AdminImportChainRequest(file: String)
  case class AdminImportChainResponse(success: Boolean)

  case class AdminBlockIPRequest(ip: String)
  case class AdminBlockIPResponse(success: Boolean)

  case class AdminUnblockIPRequest(ip: String)
  case class AdminUnblockIPResponse(success: Boolean)

  // Spec 031 S6 (contracts/pool-rpc.md): the stratum ban list's operator edits.
  case class AdminStratumBanRequest(key: String, durationSeconds: BigInt, reason: Option[String])
  case class AdminStratumBanResponse(success: Boolean)
  case class AdminStratumUnbanRequest(key: String)
  case class AdminStratumUnbanResponse(success: Boolean)
  // Spec 031 S8 (contracts/pool-rpc.md): the operator's session and drain controls.
  case class AdminStratumKickRequest(sessionId: String)
  case class AdminStratumKickResponse(success: Boolean)
  case class AdminStratumDrainRequest()
  case class AdminStratumDrainResponse(success: Boolean)
  case class AdminStratumResumeRequest()
  case class AdminStratumResumeResponse(success: Boolean)

  /** A stratum session id (data-model § Session): 16 bytes as 32 lower-case hex digits. */
  def isStratumSessionId(id: String): Boolean =
    id.length == 32 && id.forall(c => (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))

  /** `-32052 stratum disabled` (`contracts/pool-rpc.md`): a stratum method on a node whose stratum server is off;
    * `data.reason` is `disabled`.
    */
  val StratumDisabled: JsonRpcError =
    JsonRpcError(
      -32052,
      "stratum disabled",
      Some(org.json4s.JsonAST.JObject("reason" -> org.json4s.JsonAST.JString("disabled")))
    )

  /** The operator's ban table is full (`AbusePolicy.MaxAdminBans` keys banned): a server-side limit, not a bad param.
    */
  val StratumBanTableFull: Int = -32053

  /** The longest operator ban, in seconds: 30 days. */
  val MaxStratumBanSeconds: Long = 30L * 24 * 3600

  case class AdminListBlockedIPsRequest()
  case class AdminListBlockedIPsResponse(ips: List[String])

  /** core-geth: admin_addTrustedPeer / admin_removeTrustedPeer — always returns true on success. core-geth reference:
    * node/api.go AddTrustedPeer / RemoveTrustedPeer
    */
  case class AdminAddTrustedPeerRequest(enodeUrl: String)
  case class AdminAddTrustedPeerResponse(success: Boolean)

  case class AdminRemoveTrustedPeerRequest(enodeUrl: String)
  case class AdminRemoveTrustedPeerResponse(success: Boolean)

  /** core-geth: admin_maxPeers — sets max connected peers at runtime, returns true on success. core-geth reference:
    * eth/api_admin.go MaxPeers
    */
  case class AdminMaxPeersRequest(maxPeers: Int)
  case class AdminMaxPeersResponse(success: Boolean)

  // Spec 030 FR-056 (contracts/admin-allowlist.md): the node allowlist's runtime edits.
  case class AdminAllowlistEditRequest(entries: Seq[String])
  case class AdminAllowlistEditResponse(success: Boolean)
  case class AdminGetNodesAllowlistRequest()
  case class AllowlistNode(id: String, enode: Option[String], sources: Seq[String])
  case class AdminGetNodesAllowlistResponse(enabled: Boolean, file: Option[String], nodes: Seq[AllowlistNode])

  private val ValidLogLevels = Set("OFF", "ERROR", "WARN", "INFO", "DEBUG", "TRACE", "ALL")

  /** The connection limits of the node as configured (`network.peer`): `maxOutgoing` is what `admin_maxPeers` changes
    * at runtime, `maxIncoming` it does not touch, `minOutgoing` is the count below which discovery starts dials.
    */
  case class PeerLimits(minOutgoing: Int, maxOutgoing: Int, maxIncoming: Int)

  private val NodeIdHex = "[0-9a-fA-F]{128}".r

  /** One place that decides whether an enode URL may be sent to the peer manager: scheme `enode`, a user-info of
    * exactly 128 hex digits (the node id, no `0x`), a non-empty host and a port in 1..65535. A `?discport=` query is
    * ignored. The peer manager reads `uri.getUserInfo` unguarded, so a URL without a node id would throw inside the
    * actor. Returns the URI, or why it is refused.
    */
  def parseEnode(raw: String): Either[String, URI] =
    try
      val uri = new URI(raw.trim)
      if !"enode".equalsIgnoreCase(uri.getScheme) then Left("the scheme must be enode://")
      else if !Option(uri.getUserInfo).exists(id => NodeIdHex.pattern.matcher(id).matches()) then
        Left("the node id must be exactly 128 hex digits")
      else if Option(uri.getHost).forall(_.stripPrefix("[").stripSuffix("]").isEmpty) then Left("the host is missing")
      else if uri.getPort < 1 || uri.getPort > 65535 then Left("the port must be 1..65535")
      else Right(uri)
    catch case ex: java.net.URISyntaxException => Left(s"not a valid URL: ${ex.getReason}")

  /** The canonical text of an IP address literal, or None for anything else: [[BlockedIPRegistry.canonical]]. */
  def canonicalIp(raw: String): Option[String] = BlockedIPRegistry.canonical(raw)

  /** Text a caller sent, as it may be written to the log: bounded, with no control character (a newline in it would
    * forge a log line).
    */
  private[jsonrpc] def loggable(raw: String): String =
    raw.take(200).map(c => if c.isControl then '?' else c)

  // ---- the log levels as they are, and as they were (spec 029 FR-054) ------------------------------------------
  // Read and reset in process, by the dashboard's `loglevel` action; none of this is routed over JSON-RPC.

  /** A logger and its level: the one set on it, if any, and the one it logs at (its own, or the nearest ancestor's).
    */
  case class LoggerLevel(name: String, configured: Option[String], effective: String)

  /** A logger whose level was changed since the node started: the level set on it before the first change (None: it
    * inherited), the one it has now, and whether the change made the logger (no code had asked for it).
    */
  case class ChangedLogger(name: String, before: Option[String], now: String, createdByChange: Boolean)

  /** Logback's state is the JVM's, so what was changed is kept for the JVM: by `admin_changeLogLevel`, by the
    * dashboard, by whoever. A logger's first change is the one remembered: that is what a reset returns it to.
    */
  private val changedLoggers = new java.util.concurrent.ConcurrentHashMap[String, (Option[String], Boolean)]()

  private def loggerContext: LoggerContext =
    LoggerFactory.getILoggerFactory
      .asInstanceOf[LoggerContext] // interop: SLF4J returns ILoggerFactory; Logback impl is always LoggerContext

  /** `ROOT` for the root logger, whatever it was called by. */
  private def loggerName(filter: String): String =
    if filter.isEmpty || filter.equalsIgnoreCase(org.slf4j.Logger.ROOT_LOGGER_NAME) then
      org.slf4j.Logger.ROOT_LOGGER_NAME
    else filter

  /** Whether a logger of this name exists: one some code asked for, or a package above one. A name that matches none is
    * most likely mistyped, and logback would make a logger of it that nothing writes to.
    */
  def loggerExists(name: String): Boolean = loggerContext.exists(loggerName(name)) != null

  /** The loggers whose name starts with `prefix` (all of them for an empty one), by name. */
  def logLevels(prefix: String = ""): List[LoggerLevel] =
    import scala.jdk.CollectionConverters.*
    loggerContext.getLoggerList.asScala.toList
      .filter(_.getName.startsWith(prefix))
      .map(l => LoggerLevel(l.getName, Option(l.getLevel).map(_.toString), l.getEffectiveLevel.toString))
      .sortBy(_.name)

  /** One logger's level, if the logger exists. */
  def logLevel(name: String): Option[LoggerLevel] =
    Option(loggerContext.exists(loggerName(name)))
      .map(l => LoggerLevel(l.getName, Option(l.getLevel).map(_.toString), l.getEffectiveLevel.toString))

  /** The loggers changed since the node started, by name. */
  def changedLogLevels: List[ChangedLogger] =
    import scala.jdk.CollectionConverters.*
    changedLoggers.asScala.toList
      .map { case (name, (before, created)) =>
        ChangedLogger(name, before, loggerContext.getLogger(name).getEffectiveLevel.toString, created)
      }
      .sortBy(_.name)

  /** Returns every changed logger to the level it had before its first change: its own, or none, so that it inherits
    * again. A logger the change made stays (logback removes none) and inherits. The context is not reset: that would
    * take every appender off, the dashboard's log ring among them. Returns what it restored.
    */
  def resetLogLevels(): List[ChangedLogger] =
    val restored = changedLogLevels
    restored.foreach { changed =>
      loggerContext.getLogger(changed.name).setLevel(changed.before.map(Level.toLevel).orNull)
      val _ = changedLoggers.remove(changed.name)
    }
    restored

  /** Remembers `name`'s level before it is first changed. Called before the level is set. */
  private def rememberLevel(name: String): Unit =
    val created = loggerContext.exists(name) == null
    val before = Option(loggerContext.getLogger(name).getLevel).map(_.toString)
    val _ = changedLoggers.putIfAbsent(name, (before, created))

  private val adminLog = LoggerFactory.getLogger(classOf[AdminService])

  /** What `admin_changeLogLevel` does (the service's method is this): the one function that sets a level, for the
    * JSON-RPC method and for the dashboard alike (spec 029 FR-052).
    */
  def setLogLevel(req: AdminChangeLogLevelRequest): ServiceResponse[AdminChangeLogLevelResponse] = IO {
    if !ValidLogLevels.contains(req.level) then Left(JsonRpcError.InvalidParams(s"Invalid log level: ${req.level}"))
    else
      try
        val level = Level.toLevel(req.level)
        val logFilters = req.logFilters.getOrElse(List(""))
        logFilters.foreach { filter =>
          val name = loggerName(filter)
          // What it was before, so that a reset can put it back (spec 029 FR-054): whoever changes it.
          rememberLevel(name)
          val logger = loggerContext.getLogger(name)
          adminLog.debug(s"Setting $name logging level to ${req.level}")
          logger.setLevel(level)
        }
        Right(AdminChangeLogLevelResponse())
      catch
        case ex: Exception =>
          adminLog.error(s"Failed to change log level to ${req.level}", ex)
          Left(JsonRpcError.InternalError)
  }

class AdminService(
    nodeStatusHolder: AtomicReference[NodeStatus],
    peerManager: typed.ActorRef[PeerManagerActor.Command],
    blockchainReader: BlockchainReader,
    blockchainConfig: BlockchainConfig,
    peerManagerTimeout: FiniteDuration,
    datadir: String,
    blockedIPRegistry: BlockedIPRegistry,
    chainImporter: ChainImporter,
    // The node's sync status, read before admin_importChain: SyncController's GetStatus.
    syncStatus: () => IO[SyncProtocol.Status],
    // The configured connection limits, for the dashboard's previews; None where they are not known (tests).
    peerLimitsConfig: Option[AdminService.PeerLimits] = None,
    // Spec 030 FR-052: admin_addPeer and admin_addTrustedPeer refuse a node that is not on the allowlist.
    allowlist: NodeAllowlist = NodeAllowlist.Disabled,
    // Spec 030 FR-056: the store the admin_ allowlist edits persist through; None where the allowlist is off.
    allowlistStore: Option[com.chipprbots.ethereum.network.NodeAllowlistStore] = None,
    // B-093: the name admin_nodeInfo gives (go-ethereum: the node's client id, as its Hello says it), and where
    // admin_peers learns each peer's own (the Hello clientId the handshake read). None: the peers' names are not known.
    clientId: String = "fukuii",
    networkPeerManager: Option[typed.ActorRef[com.chipprbots.ethereum.network.NetworkPeerManagerActor.Command]] = None,
    // Spec 031 S6: the stratum server's abuse policy; None where stratum is off (admin_stratumBan answers -32052)
    stratumAbuse: Option[com.chipprbots.ethereum.stratum.AbusePolicy] = None,
    // Spec 031 S8: the running stratum service, for admin_stratumKick/Drain/Resume; None where stratum is off
    stratumPool: Option[com.chipprbots.ethereum.stratum.StratumPool] = None,
    // Spec 023 S5b-2 and S5b-4: the node's fence; while it is up admin_stratumDrain, admin_stratumResume and
    // admin_importChain answer -32021 (the fence stopped the stratum server, and the unfence starts it again)
    fence: com.chipprbots.ethereum.utils.FenceState = com.chipprbots.ethereum.utils.FenceState.Never
)(implicit scheduler: typed.Scheduler)
    extends Logger:
  import AdminService.*

  implicit private val timeout: Timeout = Timeout(peerManagerTimeout)

  /** Returns the canonical ECIP-1066 fork name active at the head. Chain-agnostic: uses ForkBlockNumbers from the
    * loaded blockchainConfig, so it produces the correct name for both ETC mainnet and Mordor testnet without
    * conditional logic. Forks set to Long.MaxValue (not scheduled) are excluded by the <= blockNumber filter. Mirrors
    * Besu's protocolSchedule.getByBlockHeader().getHardforkId() intent.
    *
    * The ETC forks after Spiral (Wasp, Stinger; spec 032, B-760) activate by block or by timestamp, so they are tested
    * against the head header's number and timestamp ([[EtcForkSchedule.isStingerActive]] requires Wasp).
    */
  private def activeForkName(
      blockNumber: BigInt,
      timestamp: Timestamp,
      forks: ForkBlockNumbers,
      schedule: EtcForkSchedule
  ): String =
    if schedule.isStingerActive(blockNumber, timestamp) then "Stinger"
    else if schedule.isWaspActive(blockNumber, timestamp) then "Wasp"
    else ladderForkName(blockNumber, forks)

  private def ladderForkName(blockNumber: BigInt, forks: ForkBlockNumbers): String =
    List(
      // ETH-family only (Long.MaxValue on ETC, which never names London: spec 032 FR-008).
      forks.londonBlockNumber -> "London",
      forks.spiralBlockNumber -> "Spiral",
      forks.mystiqueBlockNumber -> "Mystique",
      forks.magnetoBlockNumber -> "Magneto",
      forks.ecip1099BlockNumber -> "Thanos",
      forks.phoenixBlockNumber -> "Phoenix",
      forks.aghartaBlockNumber -> "Agharta",
      forks.atlantisBlockNumber -> "Atlantis",
      forks.difficultyBombRemovalBlockNumber -> "Defuse Difficulty Bomb",
      forks.difficultyBombContinueBlockNumber -> "Gotham",
      forks.difficultyBombPauseBlockNumber -> "Die Hard",
      forks.eip150BlockNumber -> "Gas Reprice",
      forks.homesteadBlockNumber -> "Homestead",
      forks.frontierBlockNumber -> "Frontier"
    ).filter(_._1 <= blockNumber)
      .maxByOption(_._1)
      .map(_._2)
      .getOrElse("Frontier")

  /** Besu AdminNodeInfo: enode string, id (unprefixed hex), ip, listenAddr, name, ports, protocols.eth, activeFork.
    * protocols.eth mirrors Besu's EthProtocolStatus: difficulty (hex), genesis, head, networkId. activeFork mirrors
    * Besu's protocolSchedule.getByBlockHeader().getHardforkId(). Remaining divergences: no NatService (NAT IP), no ENR
    * (discovery layer injection pending).
    */
  def nodeInfo(@unused req: AdminNodeInfoRequest): ServiceResponse[AdminNodeInfoResponse] = IO.pure {
    val status = nodeStatusHolder.get()
    val nodeId = Hex.toHexString(status.nodeId)

    val genesisHash = "0x" + Hex.toHexString(blockchainReader.genesisHeader.hash.toArray)
    val (headHash, headNumber) = blockchainReader.getBestBranch match
      case BestBranch(h, n) => (h, n)
      case _                => (org.apache.pekko.util.ByteString.empty, BigInt(0))
    val headHex = "0x" + Hex.toHexString(headHash.toArray)
    val totalDiff = blockchainReader
      .getChainWeightByHash(com.chipprbots.ethereum.domain.BlockHash(headHash))
      .map(w => "0x" + w.totalDifficulty.value.toString(16))
      .getOrElse("0x0")
    val ethInfo = EthProtocolInfo(
      difficulty = totalDiff,
      genesis = genesisHash,
      head = headHex,
      network = blockchainConfig.networkId
    )
    // The head header's timestamp, read only where an ETC fork after Spiral activates by time; 0 where it is not stored.
    val schedule = blockchainConfig.etcForkSchedule
    val headTime =
      if schedule.timestampActivations.isEmpty || headHash.isEmpty then Timestamp(0L)
      else
        blockchainReader
          .getBlockHeaderByHash(com.chipprbots.ethereum.domain.BlockHash(headHash))
          .map(_.unixTimestamp)
          .getOrElse(Timestamp(0L))
    val fork = activeForkName(headNumber, headTime, blockchainConfig.forkBlockNumbers, schedule)

    status.serverStatus match
      case ServerStatus.Listening(address) =>
        val host = Option(address.getAddress)
          .map(com.chipprbots.ethereum.network.getHostName)
          .getOrElse(address.getHostString)
        val port = address.getPort
        val listenAddr = s"$host:$port"
        val enode = s"enode://$nodeId@$listenAddr"
        Right(
          AdminNodeInfoResponse(
            enode = Some(enode),
            id = nodeId,
            ip = Some(host),
            listenAddr = Some(listenAddr),
            name = clientId,
            ports = Map("listener" -> port, "discovery" -> port),
            protocols = Map("eth" -> ethInfo),
            activeFork = fork
          )
        )
      case _ =>
        Right(
          AdminNodeInfoResponse(
            enode = None,
            id = nodeId,
            ip = None,
            listenAddr = None,
            name = clientId,
            ports = Map.empty,
            protocols = Map("eth" -> ethInfo),
            activeFork = fork
          )
        )
  }

  /** Besu AdminPeers: streams ethPeers.streamAllPeers() → PeerResult.fromEthPeer. Divergence: Fukuii asks
    * PeerManagerActor.GetPeers instead (actor-based P2P, no EthPeers).
    */
  def peers(@unused req: AdminPeersRequest): ServiceResponse[AdminPeersResponse] =
    // go-ethereum's `name` is the peer's Hello clientId; a peer still handshaking has none yet and is named by address.
    val clientIds: IO[Map[com.chipprbots.ethereum.network.PeerId, String]] = networkPeerManager match
      case None => IO.pure(Map.empty)
      case Some(npm) =>
        npm
          .askForTyped[com.chipprbots.ethereum.network.NetworkPeerManagerActor.HandshakedPeers](
            com.chipprbots.ethereum.network.NetworkPeerManagerActor.GetHandshakedPeersCmd(_)
          )
          .map(_.peers.map { case (p, info) => p.id -> info.remoteStatus.remoteClientId })
          .handleError(_ => Map.empty)
    peerManager
      .askForTyped[PeerManagerActor.Peers](PeerManagerActor.GetPeersCmd(_))
      .flatMap(peersResult => clientIds.map(names => (peersResult, names)))
      .map { (peersResult, names) =>
        val peerInfos = peersResult.peers.map { case (peer, _) =>
          AdminPeerInfo(
            id = peer.nodeId.map(bs => Hex.toHexString(bs.toArray)).getOrElse(peer.id.value),
            name = names
              .get(peer.id)
              .filter(_.nonEmpty)
              .getOrElse(s"fukuii-peer/${peer.remoteAddress.getHostString}:${peer.remoteAddress.getPort}"),
            remoteAddress = peer.remoteAddress.toString,
            inbound = peer.incomingConnection
          )
        }.toSeq
        Right(AdminPeersResponse(peerInfos))
      }
      .handleError { ex =>
        log.error("Failed to get peers for admin_peers", ex)
        Left(JsonRpcError.InternalError)
      }

  /** Besu AdminAddPeer: parses enode → DefaultPeer → peerNetwork.addMaintainedConnectionPeer(peer) → boolean. Returns
    * wasAdded=true if the peer was new to the maintained set (false for duplicate calls — aligned with Besu).
    * PeerManagerActor tracks the maintained set and schedules reconnects on disconnect.
    */
  def addPeer(req: AdminAddPeerRequest): ServiceResponse[AdminAddPeerResponse] =
    parseEnode(req.enodeUrl) match
      case Right(uri) if allowlist.refusalFor(uri).isDefined =>
        allowlist.recordRejection(inbound = false)
        IO.pure(Left(JsonRpcError.LogicError(allowlist.refusalFor(uri).getOrElse(""))))
      case Right(uri) =>
        peerManager
          .askForTyped[PeerManagerActor.AddMaintainedPeerResponse](ref =>
            PeerManagerActor.AddMaintainedPeerCmd(uri, ref)
          )
          .map(r => Right(AdminAddPeerResponse(r.wasAdded)))
          .handleError { ex =>
            log.error(s"Failed to add peer: ${loggable(req.enodeUrl)}", ex)
            Left(JsonRpcError.InternalError)
          }
      case Left(why) =>
        log.warn(s"Refused enode URL for admin_addPeer (${loggable(req.enodeUrl)}): $why")
        IO.pure(Right(AdminAddPeerResponse(false)))

  /** Besu AdminRemovePeer: peerNetwork.removeMaintainedConnectionPeer(peer) → boolean (wasRemoved). Removes from the
    * maintained set (prevents auto-reconnect) and disconnects the live connection if present. Returns true if it did
    * either; false if the node was neither maintained nor connected, or the URL is not an enode.
    */
  def removePeer(req: AdminRemovePeerRequest): ServiceResponse[AdminRemovePeerResponse] =
    parseEnode(req.enodeUrl) match
      case Right(uri) =>
        val targetId = uri.getUserInfo.toLowerCase
        val removal =
          for
            // read before the removal below, which has no answer of its own
            state <- peerManager.askForTyped[PeerManagerActor.AdminState](PeerManagerActor.GetAdminStateCmd(_))
            peersResult <- peerManager.askForTyped[PeerManagerActor.Peers](PeerManagerActor.GetPeersCmd(_))
          yield
            // Always remove from maintained set to prevent auto-reconnect
            peerManager ! PeerManagerActor.RemoveMaintainedPeerCmd(targetId)
            val matchingPeer = peersResult.peers.keys.find { peer =>
              peer.nodeId.exists(nid => Hex.toHexString(nid.toArray).toLowerCase == targetId)
            }
            matchingPeer.foreach(peer => peerManager ! PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer.id))
            val removed = matchingPeer.isDefined || state.maintainedNodeIds.contains(targetId)
            Right(AdminRemovePeerResponse(removed))
        removal.handleError { ex =>
          log.error(s"Failed to remove peer: ${loggable(req.enodeUrl)}", ex)
          Left(JsonRpcError.InternalError)
        }
      case Left(why) =>
        log.warn(s"Refused enode URL for admin_removePeer (${loggable(req.enodeUrl)}): $why")
        IO.pure(Right(AdminRemovePeerResponse(false)))

  /** Besu AdminChangeLogLevel: validates level ∈ {OFF,ERROR,WARN,INFO,DEBUG,TRACE,ALL}. If filters present: set each
    * named logger's level. If no filters: set root logger. Besu uses Log4j2 (org.apache.logging.log4j.core via
    * LogConfigurator). Fukuii uses Logback (ch.qos.logback.classic). Different backends for each project's ecosystem;
    * runtime behaviour (dynamic per-logger level changes via SLF4J) is equivalent.
    */
  def changeLogLevel(req: AdminChangeLogLevelRequest): ServiceResponse[AdminChangeLogLevelResponse] =
    AdminService.setLogLevel(req)

  def getDatadir(@unused req: AdminDatadirRequest): ServiceResponse[AdminDatadirResponse] =
    IO.pure(Right(AdminDatadirResponse(datadir)))

  /** go-ethereum `admin_exportChain(file, first?, last?)` (eth/api_admin.go): writes the canonical blocks `first..last`
    * (default: genesis to head) to `file` as a [[ChainFile]] — bare concatenated RLP blocks, gzipped when the name ends
    * in `.gz`. Refuses to overwrite an existing file, and fails with the first missing block number rather than writing
    * a file with a gap. The file appears only once complete.
    */
  def exportChain(req: AdminExportChainRequest): ServiceResponse[AdminExportChainResponse] = IO.blocking {
    if req.first.isEmpty && req.last.isDefined then
      Left(JsonRpcError.InvalidParams("last cannot be specified without first"))
    else
      val first = req.first.getOrElse(BigInt(0))
      val last = req.last.getOrElse(blockchainReader.getBestBlockNumber)
      ChainExporter
        .exportChain(blockchainReader, Paths.get(req.file), first, last)
        .left
        .map(JsonRpcError.LogicError(_))
        .map(_ => AdminExportChainResponse(true))
  }

  /** go-ethereum `admin_importChain(file)`: imports a [[ChainFile]] through the node's own block import path (full
    * validation and execution, atomic per-block commit), skipping blocks already present and stopping with an error at
    * the first block that is invalid or does not continue the local chain.
    *
    * Like geth, which holds its chain insert lock for each batch, every block is imported under
    * [[com.chipprbots.ethereum.ledger.ChainInsertLock]], so sync and the Engine API cannot execute or commit a block in
    * between. Refused while the node is syncing (SNAP or catching up): the file must continue the local head, and sync
    * is moving it. Not covered by the lock: head writes outside block execution, such as a consensus client's
    * `engine_forkchoiceUpdated`. A block whose parent stops being the head before its commit fails the import ("head
    * moved during import") rather than overwriting the head — detach or stop the consensus client while running
    * admin_importChain on a live node, or use the offline `import` command. Synchronous, as in geth: a long import
    * outlives the HTTP request timeout (`pekko.http.server.request-timeout`), the import carries on, and its outcome is
    * logged. The offline `import` command is the better route for large files.
    */
  def importChain(req: AdminImportChainRequest): ServiceResponse[AdminImportChainResponse] =
    // spec 023 S5b-4: no new import while the node is fenced; one under way stops at its next block (ChainImporter)
    if fence.isFenced then refusedWhileFenced("admin_importChain")
    else importChainUnfenced(req)

  private def importChainUnfenced(req: AdminImportChainRequest): ServiceResponse[AdminImportChainResponse] =
    syncStatus().attempt.flatMap {
      case Right(SyncProtocol.Status.Syncing(_, blocks, _)) =>
        IO.pure(
          Left(
            JsonRpcError.LogicError(
              s"admin_importChain refused: the node is syncing (block ${blocks.current} of ${blocks.target}); " +
                "import once sync is done, or stop the node and use the offline `import` command"
            )
          )
        )
      case Left(e) =>
        IO.pure(
          Left(JsonRpcError.LogicError(s"admin_importChain refused: could not read the sync status (${e.getMessage})"))
        )
      case Right(_) =>
        IO.blocking {
          chainImporter
            .importChainFileStrict(req.file)(using blockchainConfig)
            .left
            .map { failure =>
              failure.fault match
                // the fence stopped it at a block boundary, and it says how far it got; any other failure is said as
                // it is, fenced or not (forge N3)
                case _ if failure.fenced =>
                  JsonRpcError.IngestFenced.copy(data = Some(org.json4s.JString(failure.describe)))
                // another thread's adoption holds the head: nothing of the block was written, ask again (B-462)
                case Some(_: com.chipprbots.ethereum.db.storage.pathstate.StateBusy) =>
                  JsonRpcError.HeadBusy.copy(data = Some(org.json4s.JString(failure.describe)))
                case _ => JsonRpcError.LogicError(failure.describe)
            }
            .map(_ => AdminImportChainResponse(true))
        }
    }

  /** Blocks an IP address (B-277): the node refuses inbound connections from it, does not dial it (any path, maintained
    * and trusted peers included) and disconnects the peers connected from it now. Discovery drops its UDP packets and
    * sends it none (B-288). The block lasts until the node restarts; `network.peer.blocked-ips` keeps one across
    * restarts. The address must be an IP literal (never resolved); it is kept in its canonical form. The response is
    * whether the address was newly blocked.
    */
  def blockIP(req: AdminBlockIPRequest): ServiceResponse[AdminBlockIPResponse] =
    canonicalIp(req.ip) match
      case None => IO.pure(Left(JsonRpcError.InvalidParams(s"Not an IP address literal: ${req.ip}")))
      case Some(ip) =>
        IO(blockedIPRegistry.block(ip)).flatMap { added =>
          if added then log.info(s"Blocked IP: $ip")
          disconnectPeersAt(ip).map(_ => Right(AdminBlockIPResponse(added)))
        }

  /** Bans a stratum key (spec 031 S6, `contracts/pool-rpc.md`): `ip:<address>` (an IP literal, never resolved) or
    * `login:<0x address>`, for `durationSeconds` (1 s to 30 days), with an optional reason. The connections open that
    * it covers are closed, and new ones (an IP) or logins (a login) are refused until it ends. It lasts until it ends
    * or the node restarts. An operator's ban applies to a whitelisted address too.
    */
  def stratumBan(req: AdminStratumBanRequest): ServiceResponse[AdminStratumBanResponse] =
    stratumAbuse match
      case None => IO.pure(Left(StratumDisabled))
      case Some(policy) =>
        com.chipprbots.ethereum.stratum.BanKey.parse(req.key) match
          case Left(why) => IO.pure(Left(JsonRpcError.InvalidParams(s"Not a stratum ban key: $why")))
          case Right(_) if req.durationSeconds < 1 || req.durationSeconds > MaxStratumBanSeconds =>
            IO.pure(Left(JsonRpcError.InvalidParams(s"durationSeconds must be within 1 and $MaxStratumBanSeconds")))
          case Right(key) =>
            val reason = loggable(req.reason.getOrElse("operator"))
            // the policy logs the ban; past its cap of operator bans the call is refused with -32053, naming why
            IO {
              policy
                .tryBan(key, scala.concurrent.duration.Duration(req.durationSeconds.toLong, "seconds"), reason)
                .left
                .map(why => JsonRpcError(StratumBanTableFull, why, None))
                .map(_ => AdminStratumBanResponse(true))
            }

  /** Lifts a stratum ban (spec 031 S6); `true` where the key was banned, `false` where it was not. */
  def stratumUnban(req: AdminStratumUnbanRequest): ServiceResponse[AdminStratumUnbanResponse] =
    stratumAbuse match
      case None => IO.pure(Left(StratumDisabled))
      case Some(policy) =>
        com.chipprbots.ethereum.stratum.BanKey.parse(req.key) match
          case Left(why) => IO.pure(Left(JsonRpcError.InvalidParams(s"Not a stratum ban key: $why")))
          case Right(key) =>
            IO {
              val lifted = policy.unban(key)
              if lifted then log.info(s"Stratum unban: $key")
              Right(AdminStratumUnbanResponse(lifted))
            }

  /** Closes one stratum session (spec 031 S8), as a ban closes one: its replies already queued are written, then it
    * ends (its `session.closed` says `abuse`). `true` where it was open, `false` where no session has that id. The
    * miner may connect again: a ban keeps it out.
    */
  def stratumKick(req: AdminStratumKickRequest): ServiceResponse[AdminStratumKickResponse] =
    stratumPool match
      case None => IO.pure(Left(StratumDisabled))
      case Some(_) if !isStratumSessionId(req.sessionId) =>
        IO.pure(Left(JsonRpcError.InvalidParams("sessionId must be 32 lower-case hex digits")))
      case Some(pool) =>
        IO {
          val kicked = pool.kick(req.sessionId)
          if kicked then log.info(s"Stratum session ${req.sessionId} kicked by the operator")
          Right(AdminStratumKickResponse(kicked))
        }

  /** Drains the stratum service (spec 031 S8): new connections are refused (`refused_drain`) until
    * `admin_stratumResume`, and the sessions open keep their work, for a planned restart behind a failover pair. `true`
    * where it was accepting, `false` where it was drained already. Held in memory: a restart accepts again.
    */
  def stratumDrain(req: AdminStratumDrainRequest): ServiceResponse[AdminStratumDrainResponse] =
    val _ = req
    stratumPool match
      case None                      => IO.pure(Left(StratumDisabled))
      case Some(_) if fence.isFenced => refusedWhileFenced("admin_stratumDrain")
      case Some(pool) =>
        IO {
          val changed = pool.drain()
          if changed then log.info("Stratum drained by the operator: new connections are refused")
          Right(AdminStratumDrainResponse(changed))
        }

  /** Accepts stratum connections again after `admin_stratumDrain` (spec 031 S8); `true` where it was drained. */
  def stratumResume(req: AdminStratumResumeRequest): ServiceResponse[AdminStratumResumeResponse] =
    val _ = req
    stratumPool match
      case None                      => IO.pure(Left(StratumDisabled))
      case Some(_) if fence.isFenced => refusedWhileFenced("admin_stratumResume")
      case Some(pool) =>
        IO {
          val changed = pool.resume()
          if changed then log.info("Stratum resumed by the operator: new connections are accepted")
          Right(AdminStratumResumeResponse(changed))
        }

  // spec 023 S5b-2: answered -32021; said at debug, as the getWork refusal is: a client polling through a long fence
  // would flood the log at WARN, and the fence itself is said where it is raised
  private def refusedWhileFenced[A](method: String): IO[Either[JsonRpcError, A]] =
    IO {
      log.debug(s"$method refused: the node is fenced")
      Left(JsonRpcError.IngestFenced)
    }

  /** Disconnects every peer connected from `ip` (canonical form), by the same command `admin_removePeer` uses. A
    * failure to reach the peer manager is logged: the block stands, and refuses the next connection anyway.
    */
  private def disconnectPeersAt(ip: String): IO[List[com.chipprbots.ethereum.network.PeerId]] =
    IO.defer(peerManager.askForTyped[PeerManagerActor.Peers](PeerManagerActor.GetPeersCmd(_)))
      .map { peersResult =>
        val atAddress = peersResult.peers.keys.toList.filter { peer =>
          Option(peer.remoteAddress.getAddress).map(_.getHostAddress).contains(ip) ||
          canonicalIp(peer.remoteAddress.getHostString).contains(ip)
        }
        atAddress.foreach(peer => peerManager ! PeerManagerActor.DisconnectPeerFireAndForgetCmd(peer.id))
        atAddress.map(_.id)
      }
      .handleError { ex =>
        log.warn(s"Could not disconnect the peers at $ip: ${ex.getMessage}")
        Nil
      }

  /** Unblocks an IP address. Where it was blocked by the operator, any automatic blacklist entry for it is cleared too,
    * so that nothing keeps refusing it, and the maintained peers at it are dialled again (a dial the block refused
    * ended their retries). An address that was not blocked is left as it is. The response is whether it was blocked by
    * the operator.
    */
  def unblockIP(req: AdminUnblockIPRequest): ServiceResponse[AdminUnblockIPResponse] =
    canonicalIp(req.ip) match
      case None => IO.pure(Left(JsonRpcError.InvalidParams(s"Not an IP address literal: ${req.ip}")))
      case Some(ip) =>
        IO(blockedIPRegistry.unblock(ip)).flatMap { removed =>
          if !removed then IO.pure(Right(AdminUnblockIPResponse(false)))
          else
            log.info(s"Unblocked IP: $ip")
            // The block is lifted whatever the peer manager says: a failure to reach it is logged, as for the entry.
            IO(peerManager ! PeerManagerActor.RedialMaintainedAtCmd(ip))
              .handleError(ex => log.warn(s"Could not re-dial the maintained peers at $ip: ${ex.getMessage}"))
              .flatMap(_ => clearAutomaticEntry(ip))
              .map(_ => Right(AdminUnblockIPResponse(true)))
        }

  private def clearAutomaticEntry(ip: String): IO[Unit] =
    IO.defer(
      peerManager.askForTyped[PeerManagerActor.RemoveFromBlacklistResponse](ref =>
        PeerManagerActor.RemoveFromBlacklistCmd(PeerManagerActor.RemoveFromBlacklistRequest(ip), ref)
      )
    ).attempt
      .map {
        case Left(ex) => log.warn(s"Could not clear the blacklist entry of $ip: ${ex.getMessage}")
        case Right(_) => ()
      }

  def listBlockedIPs(@unused req: AdminListBlockedIPsRequest): ServiceResponse[AdminListBlockedIPsResponse] = IO {
    Right(AdminListBlockedIPsResponse(blockedIPRegistry.all.toList.sorted))
  }

  /** core-geth admin_addTrustedPeer: adds peer to trusted set (bypasses max-peer limit). Always returns true — mirrors
    * core-geth node/api.go AddTrustedPeer returning (true, nil).
    */
  def addTrustedPeer(req: AdminAddTrustedPeerRequest): ServiceResponse[AdminAddTrustedPeerResponse] =
    parseEnode(req.enodeUrl) match
      case Right(uri) if allowlist.refusalFor(uri).isDefined =>
        allowlist.recordRejection(inbound = false)
        IO.pure(Left(JsonRpcError.LogicError(allowlist.refusalFor(uri).getOrElse(""))))
      case Right(uri) =>
        peerManager
          .askForTyped[PeerManagerActor.AddTrustedPeerResponse](ref => PeerManagerActor.AddTrustedPeerCmd(uri, ref))
          .map(r => Right(AdminAddTrustedPeerResponse(r.success)))
          .handleError { ex =>
            log.error(s"Failed to add trusted peer: ${loggable(req.enodeUrl)}", ex)
            Left(JsonRpcError.InternalError)
          }
      case Left(why) =>
        log.warn(s"Refused enode URL for admin_addTrustedPeer (${loggable(req.enodeUrl)}): $why")
        IO.pure(Right(AdminAddTrustedPeerResponse(false)))

  /** core-geth admin_removeTrustedPeer: removes from trusted set; does NOT disconnect. Always returns true — mirrors
    * core-geth node/api.go RemoveTrustedPeer returning (true, nil).
    */
  def removeTrustedPeer(req: AdminRemoveTrustedPeerRequest): ServiceResponse[AdminRemoveTrustedPeerResponse] =
    parseEnode(req.enodeUrl) match
      case Right(uri) =>
        val targetNodeId = uri.getUserInfo.toLowerCase
        peerManager
          .askForTyped[PeerManagerActor.RemoveTrustedPeerResponse](ref =>
            PeerManagerActor.RemoveTrustedPeerCmd(targetNodeId, ref)
          )
          .map(r => Right(AdminRemoveTrustedPeerResponse(r.success)))
          .handleError { ex =>
            log.error(s"Failed to remove trusted peer: ${loggable(req.enodeUrl)}", ex)
            Left(JsonRpcError.InternalError)
          }
      case Left(why) =>
        log.warn(s"Refused enode URL for admin_removeTrustedPeer (${loggable(req.enodeUrl)}): $why")
        IO.pure(Right(AdminRemoveTrustedPeerResponse(false)))

  /** core-geth admin_maxPeers: sets max connected peers at runtime. core-geth reference: eth/api_admin.go MaxPeers —
    * sets handler.maxPeers + p2pServer.MaxPeers.
    */
  /** `admin_addNodesToAllowlist` and `admin_removeNodesFromAllowlist` (spec 030 FR-056, FR-057): all-or-nothing, the
    * file written before the answer. Every successful edit is logged at INFO with the caller (FR-059): its identity
    * rule's name, or the transport for an IPC or anonymous caller.
    */
  def editAllowlist(
      op: com.chipprbots.ethereum.network.AllowlistEdit,
      req: AdminAllowlistEditRequest,
      caller: String
  ): ServiceResponse[AdminAllowlistEditResponse] = IO {
    import com.chipprbots.ethereum.network.EditError
    import com.chipprbots.ethereum.network.NodeAllowlistStore
    allowlistStore match
      case None => Left(JsonRpcError.LogicError(NodeAllowlistStore.DisabledMessage))
      case Some(store) =>
        store.edit(op, req.entries) match
          case Right(n) =>
            val ids = req.entries.flatMap(e =>
              com.chipprbots.ethereum.network.NodeAllowlist
                .parseEntry(e)
                .toOption
                .map(p => NodeAllowlistStore.prefix(p.id))
            )
            val verb = if op == com.chipprbots.ethereum.network.AllowlistEdit.Add then "added" else "removed"
            log.info(s"Allowlist: $verb $n node(s) [${ids.mkString(", ")}] by $caller")
            Right(AdminAllowlistEditResponse(true))
          case Left(EditError.InvalidParams(message)) => Left(JsonRpcError.InvalidParams(message))
          case Left(EditError.Refused(message))       => Left(JsonRpcError.LogicError(message))
  }

  /** `admin_getNodesAllowlist` (FR-056): whether the allowlist is on, its file, and every listed node, by id. */
  def getNodesAllowlist(@unused req: AdminGetNodesAllowlistRequest): ServiceResponse[AdminGetNodesAllowlistResponse] =
    IO.pure {
      import com.chipprbots.ethereum.network.NodeAllowlistStore
      Right(
        AdminGetNodesAllowlistResponse(
          enabled = allowlist.enabled,
          file = allowlistStore.flatMap(_.filePath).map(_.toString),
          nodes = allowlist.snapshot.entries.values.toSeq
            .map(e =>
              AllowlistNode(
                com.chipprbots.ethereum.utils.Hex.toHexString(e.id.toArray),
                e.enode.map(_.toString),
                e.sources.toSeq.sortBy(_.ordinal).map(NodeAllowlistStore.sourceName)
              )
            )
            .sortBy(_.id)
        )
      )
    }

  def maxPeers(req: AdminMaxPeersRequest): ServiceResponse[AdminMaxPeersResponse] =
    // A negative limit means nothing. 0 is accepted, as it always was: the node then dials no one.
    if req.maxPeers < 0 then
      IO.pure(Left(JsonRpcError.InvalidParams(s"maxPeers must not be negative, got ${req.maxPeers}")))
    else
      peerManager
        .askForTyped[PeerManagerActor.SetMaxPeersResponse](ref => PeerManagerActor.SetMaxPeersCmd(req.maxPeers, ref))
        .map(r => Right(AdminMaxPeersResponse(r.success)))
        .handleError { ex =>
          log.error(s"Failed to set max peers to ${req.maxPeers}", ex)
          Left(JsonRpcError.InternalError)
        }

  /** The operator-set state of the peer manager: the override of the outgoing limit and the limit in force, the trusted
    * node ids and the maintained node ids (spec 029). Read-only, not routed over JSON-RPC.
    */
  def adminState(): ServiceResponse[PeerManagerActor.AdminState] =
    peerManager
      .askForTyped[PeerManagerActor.AdminState](PeerManagerActor.GetAdminStateCmd(_))
      .map[Either[JsonRpcError, PeerManagerActor.AdminState]](state => Right(state))
      .handleError { ex =>
        log.error("Failed to read the peer manager's admin state", ex)
        Left(JsonRpcError.InternalError)
      }

  /** The configured connection limits, if the node gave them (spec 029 previews). The incoming limit and the minimum of
    * outgoing peers are not in [[adminState]]: the actor holds them as configuration.
    */
  def peerLimits: Option[PeerLimits] = peerLimitsConfig
