package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.Behavior
import org.apache.pekko.actor.typed.PostStop
import org.apache.pekko.actor.typed.Signal
import org.apache.pekko.actor.typed.scaladsl.ActorContext
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.actor.typed.scaladsl.TimerScheduler
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.Resource
import cats.effect.unsafe.IORuntime
import cats.syntax.all.*

import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success

import com.chipprbots.scalanet.discovery.ethereum.AddressLimits
import com.chipprbots.scalanet.discovery.ethereum.RejectReason
import org.bouncycastle.util.encoders.Hex

import com.chipprbots.ethereum.db.storage.KnownNodesStorage

object PeerDiscoveryManager:

  // The candidates are filled by one [[RandomNodeFeeder]] for each protocol and drained by GetRandomNodeInfoReq.
  private type Discovery = (NodeSource, DialCandidates)

  sealed trait Command
  case object Start extends Command
  case object Stop extends Command
  final private case class StartAttempt(result: Either[Throwable, (Discovery, IO[Unit])]) extends Command
  final private case class StopAttempt(result: Either[Throwable, Unit]) extends Command
  final private case class DnsNodesFound(nodes: Set[Node]) extends Command
  final case class GetDiscoveredNodesInfoReq(replyTo: ActorRef[DiscoveredNodesInfo]) extends Command
  final case class GetRandomNodeInfoReq(replyTo: ActorRef[RandomNodeInfo]) extends Command

  /** We connected to this node, and it is a peer. */
  final case class PeerConnected(nodeId: ByteString) extends Command

  /** The static and trusted peers, all of them, by id. Like bootstrap nodes, they have no limits. */
  final case class OperatorPeers(nodeIds: Set[ByteString]) extends Command

  /** Timers of the running service. */
  sealed private[discovery] trait Tick extends Command
  private case object CheckEnrolment extends Tick
  private[discovery] case object EnrolmentOverdue extends Tick
  private case object LogStatus extends Tick

  /** Legacy Classic-only messages — NOT part of Command. Used by the Classic bridge in NodeBuilder to translate
    * fire-and-forget Classic requests into typed ask-with-replyTo requests. Remove once PeerManagerActor is migrated to
    * Typed.
    */
  case object GetDiscoveredNodesInfo
  case object GetRandomNodeInfo

  final case class DiscoveredNodesInfo(nodes: Set[Node])
  final case class RandomNodeInfo(node: Node)

  /** How long one GetRandomNodeInfoReq waits for the feeder before giving up without a reply. Below PeerManager's ask
    * timeout (`update-nodes-interval`, 15 s) so an unanswered request does not keep a waiting fiber past its asker.
    */
  private[discovery] val RandomNodeWait: FiniteDuration = 10.seconds

  /** How often to look whether a bootstrap node has answered, until one has. */
  private[discovery] val EnrolmentCheckPeriod: FiniteDuration = 1.second

  /** How long after the start to warn that no bootstrap node has answered. */
  private[discovery] val EnrolmentGrace: FiniteDuration = 60.seconds

  /** How often to log the state of discovery while the node looks for peers. */
  private[discovery] val StatusLogPeriod: FiniteDuration = 5.minutes

  /** The most bootstrap nodes to name in a log line. */
  private val MaxNodesInLog = 10

  def apply(
      localNodeId: ByteString,
      discoveryConfig: DiscoveryConfig,
      knownNodesStorage: KnownNodesStorage,
      discoveryServiceResource: Resource[IO, NodeSource],
      randomNodeBufferSize: Int = 0,
      dnsLookup: DnsDiscovery.TxtLookup = DnsDiscovery.JndiTxtLookup,
      dnsForkIdFilter: Option[DnsDiscovery.EnrForkIdFilter] = None,
      status: DiscoveryStatus = DiscoveryStatus()
  )(using runtime: IORuntime): Behavior[Command] =
    Behaviors.setup { ctx =>
      // Capture ctx.log on the actor thread once; use this `log` val (plain SLF4J) in
      // IO/Future callbacks that run on CE worker threads — ctx.log itself enforces
      // checkCurrentActorThread() and will throw if called off-thread.
      val log = ctx.log
      val self = ctx.self

      val alreadyDiscoveredNodes: Vector[Node] =
        if !discoveryConfig.reuseKnownNodes then Vector.empty
        else
          val bootstrapNodes: Set[Node] = discoveryConfig.bootstrapNodes
          val knownNodes: Set[Node] =
            if !discoveryConfig.discoveryEnabled then Set.empty
            else knownNodesStorage.getKnownNodes.map(Node.fromUri)
          (bootstrapNodes ++ knownNodes).filterNot(n => n.id == localNodeId).toVector

      // Set on the actor thread, read by the search.
      val operatorPeers = new AtomicReference(Set.empty[ByteString])
      def isConfigured(id: ByteString): Boolean =
        discoveryConfig.bootstrapIds(id) || operatorPeers.get.contains(id)

      val discoveryResources: Resource[IO, Discovery] = for
        source <- discoveryServiceResource
        candidates <- Resource.eval(DialCandidates(math.max(1, randomNodeBufferSize), isConfigured))
        // ONE feeder per protocol of the running service, cancelled with it (task #52). It used to be a stream compiled afresh by every
        // GetRandomNodeInfoReq, i.e. one full Kademlia lookup per request with no bound on how many ran at once.
        // IO.defer: a fresh lookup per round, not one captured IO reused forever (PR #1090).
        _ <- source.feeds.traverse_ { feed =>
          RandomNodeFeeder
            .supervised(
              lookup = candidates.awaitRoom(feed.protocol) >>
                IO.defer(feed.lookup).map(_.filter(_.node.id != localNodeId)),
              offer = (found: NodeSource.Found) =>
                if found.mayBeDialled then
                  candidates
                    .offer(feed.protocol, found)
                    .map(if _ then RandomNodeFeeder.Offered.Taken else RandomNodeFeeder.Offered.Refused)
                else IO.pure(RandomNodeFeeder.Offered.Stranger),
              idOf = _.node.id,
              minDelay = feed.pause
            )
            .background
        }
      yield (source, candidates)

      // EIP-1459 candidates found so far by the background DNS walk, and how to cancel that walk. Actor-confined plain
      // vars (P10): the walk's threads only send DnsNodesFound, they never touch these.
      var dnsNodes: Set[Node] = Set.empty
      var cancelDnsWalk: Option[() => Future[Unit]] = None

      /** A public list has no business with addresses of the local network, unless we are on one ourselves. If our own
        * address is not in the settings, we take it for a public one.
        */
      def withoutLocal(nodes: Set[Node]): IO[Set[Node]] =
        IO.blocking(discoveryConfig.host.exists(host => AddressLimits.isExempt(InetAddress.getByName(host))))
          .handleErrorWith(ex => IO(log.warn("Cannot resolve network.discovery.host: {}", ex.getMessage)).as(false))
          .map(isLocal => if isLocal then nodes else nodes.filterNot(node => AddressLimits.isExempt(node.addr)))

      /** Walk the configured DNS trees off the actor and off `main`, on the discovery runtime's blocking pool. Config
        * load no longer waits for DNS (H9): the static and bootstrap nodes are served from the first request, and these
        * join them as the walk finds them. The trees are walked again every `dnsWalk.recheckInterval` until Stop
        * (B-035), and the nodes a later walk finds that an earlier one did not join them the same way.
        */
      def startDnsWalk(): Unit =
        if cancelDnsWalk.isEmpty && discoveryConfig.dnsTrees.nonEmpty then
          given IORuntime = runtime
          log.info("Resolving {} DNS discovery tree(s) in the background", discoveryConfig.dnsTrees.size)
          val (_, cancel) = DnsDiscovery
            .seedPeriodically(
              discoveryConfig.dnsTrees,
              dnsLookup,
              discoveryConfig.dnsWalk,
              dnsForkIdFilter,
              nodes => withoutLocal(nodes).flatMap(found => IO(self ! DnsNodesFound(found)))
            )
            .unsafeToFutureCancelable()
          cancelDnsWalk = Some(cancel)

      def stopDnsWalk(): Unit =
        cancelDnsWalk.foreach(cancel => cancel())
        cancelDnsWalk = None

      /** Remember `nodes` as candidates; returns the ones not seen before. */
      def acceptDnsNodes(nodes: Set[Node]): Set[Node] =
        val fresh = nodes.filterNot(n => n.id == localNodeId || dnsNodes.contains(n))
        dnsNodes = dnsNodes ++ fresh
        fresh

      /** Hand DNS-found nodes to the running discovery service, as enrollment hands it the bootstrap nodes: bond with
        * each and fetch its ENR so it can join the routing table. Unbounded like enrollment; the walk delivers nodes
        * over seconds, not all at once.
        */
      def enrollDnsNodes(source: NodeSource, nodes: Set[Node]): Unit =
        if nodes.nonEmpty then
          given IORuntime = runtime
          source
            .addPublished(nodes)
            .unsafeToFuture()
            .onComplete {
              case Success(failed) =>
                if failed > 0 then log.debug("{} of {} DNS node(s) could not be added to discovery", failed, nodes.size)
              case Failure(ex) => log.warn("Failed to add DNS nodes to discovery: {}", ex.getMessage)
            }(using runtime.compute)

      // The allocated service's release, run exactly once: by Stop, or by PostStop when the actor is stopped without a
      // Stop (its parent or the actor system stopping it). Without the PostStop path a stopped manager left the service
      // and its random-node feeder fiber running for the life of the JVM. Both sides set their own flag, then check the
      // other's, and take the release with getAndSet, so an allocation that finishes as the actor stops is still released.
      val heldRelease = new AtomicReference[Option[IO[Unit]]](None)
      val actorStopped = new AtomicBoolean(false)

      def takeRelease(): Option[IO[Unit]] = heldRelease.getAndSet(None)

      // After a Stop nothing is held, and the runtime may be closed already.
      def releaseAfterStop(): Unit =
        takeRelease().foreach {
          _.handleErrorWith(ex => IO(log.warn("Failed to release peer discovery after the manager stopped", ex)))
            .unsafeRunAndForget()(using runtime)
        }

      def startDiscoveryService(): Unit =
        given IORuntime = runtime
        discoveryResources.allocated
          .unsafeToFuture()
          .onComplete {
            case Failure(ex) => ctx.self ! StartAttempt(Left(ex))
            case Success(result) =>
              heldRelease.set(Some(result._2))
              if actorStopped.get then releaseAfterStop()
              else ctx.self ! StartAttempt(Right(result))
          }(using runtime.compute)

      def stopDiscoveryService(): Unit =
        given IORuntime = runtime
        takeRelease()
          .getOrElse(IO.unit)
          .unsafeToFuture()
          .onComplete {
            case Failure(ex) => ctx.self ! StopAttempt(Left(ex))
            case Success(_)  => ctx.self ! StopAttempt(Right(()))
          }(using runtime.compute)

      def sendDiscoveredNodesInfo(
          maybeSource: Option[NodeSource],
          replyTo: ActorRef[DiscoveredNodesInfo]
      ): Unit =
        given IORuntime = runtime
        // Snapshot on the actor thread: the IO below runs later, on another one. DNS nodes are bootstrap-like, so
        // they are served exactly when the bootstrap nodes are.
        val dnsCandidates: Set[Node] = if discoveryConfig.reuseKnownNodes then dnsNodes else Set.empty
        val task: IO[DiscoveredNodesInfo] =
          val base: IO[Set[Node]] = maybeSource.fold(IO.pure(Set.empty[Node]))(_.nodes)
          base
            .map(_ ++ alreadyDiscoveredNodes ++ dnsCandidates)
            // A node without a TCP port takes part in discovery only. The configured nodes can have some too.
            .map(_.filterNot(n => n.id == localNodeId || n.tcpPort == 0))
            .flatTap(nodes => IO(log.debug("Discovered nodes snapshot ({} total) sent", nodes.size.toString)))
            .map(DiscoveredNodesInfo(_))
        task.attempt
          .unsafeToFuture()
          .onComplete {
            case Success(Right(result)) => replyTo ! result
            case Success(Left(ex))      => log.error("Failed to get discovered nodes: {}", ex.getMessage)
            case Failure(ex)            => log.error("Unexpected failure getting discovered nodes: {}", ex.getMessage)
          }(using runtime.compute)

      def sendRandomNodeInfo(
          candidates: DialCandidates,
          replyTo: ActorRef[RandomNodeInfo]
      ): Unit =
        given IORuntime = runtime
        val task: IO[Option[RandomNodeInfo]] =
          // Cancel-safe: a request that times out loses no node.
          candidates.take.map(Option(_)).timeoutTo(RandomNodeWait, IO.pure(None)).flatMap {
            case None =>
              IO(log.debug("No random node candidate within {}; the asker will retry", RandomNodeWait)).as(None)
            case Some(node) =>
              IO(log.debug("Random node candidate {} delivered", formatNodeForLogs(node)))
                .as(Some(RandomNodeInfo(node)))
          }
        task.attempt
          .unsafeToFuture()
          .onComplete {
            case Success(Right(Some(result))) => replyTo ! result
            case Success(Right(None))         => ()
            case Success(Left(ex))            => log.error("Failed to get random node: {}", ex.getMessage)
            case Failure(ex)                  => log.error("Unexpected failure getting random node: {}", ex.getMessage)
          }(using runtime.compute)

      // Whether the peer manager asked for candidates since the last status line: it does while it wants peers.
      var peersWanted = false

      // The protocols that run; one that is on in the configuration may have failed to start.
      var protocols = status.searching(discoveryConfig)
      // Protocols whose enrolment is not reported yet.
      var enrolling = protocols

      def checkEnrolment(timers: TimerScheduler[Command]): Unit =
        val (done, waiting) = enrolling.partition { case (_, stats) => stats.table.bootnodesAnswered > 0 }
        enrolling = waiting
        if waiting.isEmpty then timers.cancel(CheckEnrolment)
        if waiting.isEmpty then timers.cancel(EnrolmentOverdue)
        done.foreach { case (protocol, stats) =>
          log.info(
            "Discovery enrolled: protocol={} bootnodesAnswered={} bootnodes={}",
            protocol,
            stats.table.bootnodesAnswered,
            stats.table.bootnodes
          )
        }

      /** The bootstrap nodes a protocol starts from. */
      def bootnodesOf(protocol: String): List[Node] =
        if protocol == status.of(DialFilter.Protocol.Discv5)._1 then
          discoveryConfig.discoveryStartNodes.toList.map(b => NodeSource.toNode(b.node))
        else discoveryConfig.bootstrapNodes.toList

      def warnNotEnrolled(): Unit =
        // The answer may have come since the last look at it.
        val (enrolled, overdue) = protocols.partition { case (_, stats) => stats.table.bootnodesAnswered > 0 }
        overdue.foreach { case (protocol, _) =>
          val bootnodes = bootnodesOf(protocol)
          if bootnodes.nonEmpty then
            val names = bootnodes.take(MaxNodesInLog).map(formatNodeForLogs).mkString(", ")
            val more = if bootnodes.size > MaxNodesInLog then s" and ${bootnodes.size - MaxNodesInLog} more" else ""
            val message =
              s"No bootstrap node answered within $EnrolmentGrace: protocol=$protocol bootnodes=[$names$more]."
            lazy val others = enrolled.map(_._1).mkString(",")
            if enrolled.isEmpty then log.warn("{} Check that UDP is not blocked.", message)
            // The nodes of discv4 are `enode://` ones, which should answer it. Both protocols use one socket, so an answer
            // over discv5 rules out blocked UDP, the router and another program on the port.
            else if protocol == status.of(DialFilter.Protocol.Discv4)._1 then
              log.warn(
                "{} Over {} one did, so UDP gets through. Check this machine's clock or time service: discv4 packets " +
                  "expire, and a wrong clock gets them ignored. If the clock is right, these nodes do not answer " +
                  "discv4 at the moment, and there is nothing to do while peers are found.",
                message,
                others
              )
            // On a chain whose bootstrap nodes speak only discv4 this is every start of a healthy node.
            else log.info("{} Over {} one did, so these may not speak it.", message, others)
        }

      def logStatus(): Unit =
        if peersWanted then
          protocols.foreach { case (protocol, stats) =>
            val table = stats.table
            log.info(
              "Discovery status: protocol={} nodes={} live={} withEth={} discoveryOnly={} lookups={} found={} rejected=[{}]",
              protocol,
              table.nodes,
              table.live,
              table.withEth,
              table.withoutTcp,
              stats.lookups,
              stats.nodesFound,
              RejectReason.values.map(r => s"${r.label}=${stats.rejected(r)}").mkString(" ")
            )
          }
        peersWanted = false

      // The service hasn't been started yet; serves static known nodes only.
      val onPostStop: PartialFunction[(ActorContext[Command], Signal), Behavior[Command]] = { case (_, PostStop) =>
        actorStopped.set(true)
        stopDnsWalk()
        releaseAfterStop()
        Behaviors.same
      }

      def init(): Behavior[Command] = Behaviors
        .receiveMessage[Command] {
          case GetDiscoveredNodesInfoReq(replyTo) =>
            sendDiscoveredNodesInfo(None, replyTo)
            Behaviors.same

          case GetRandomNodeInfoReq(_) =>
            // Discovery not running; no reply — caller retries on next tick.
            Behaviors.same

          case Start =>
            // DNS seeding is a candidate source in its own right, so it runs even with discv4 itself disabled.
            startDnsWalk()
            if discoveryConfig.discoveryEnabled then
              ctx.log.info("Starting peer discovery...")
              startDiscoveryService()
              starting()
            else
              ctx.log.info("Peer discovery is disabled.")
              Behaviors.same

          case DnsNodesFound(nodes) =>
            acceptDnsNodes(nodes)
            Behaviors.same

          case Stop =>
            stopDnsWalk()
            Behaviors.same

          case OperatorPeers(nodeIds) =>
            operatorPeers.set(nodeIds)
            Behaviors.same

          case _: StartAttempt | _: StopAttempt | _: Tick | _: PeerConnected =>
            Behaviors.same
        }
        .receiveSignal(onPostStop)

      // Waiting for discoveryResources.allocated to complete; still serves static nodes.
      def starting(): Behavior[Command] = Behaviors
        .receiveMessage[Command] {
          case GetDiscoveredNodesInfoReq(replyTo) =>
            sendDiscoveredNodesInfo(None, replyTo)
            Behaviors.same

          case GetRandomNodeInfoReq(_) =>
            Behaviors.same

          case Start =>
            Behaviors.same

          case DnsNodesFound(nodes) =>
            acceptDnsNodes(nodes)
            Behaviors.same

          case Stop =>
            ctx.log.info("Stopping peer discovery...")
            stopDnsWalk()
            stopping()

          case StartAttempt(Right((discovery, _))) =>
            ctx.log.info("Peer discovery started.")
            // DNS nodes that beat the service to it are enrolled now.
            enrollDnsNodes(discovery._1, dnsNodes)
            started(discovery)

          case StartAttempt(Left(ex)) =>
            ctx.log.warn(
              "Failed to start peer discovery; will keep running without discovery (static/known nodes only).",
              ex
            )
            init()

          case OperatorPeers(nodeIds) =>
            operatorPeers.set(nodeIds)
            Behaviors.same

          case _: StopAttempt | _: Tick | _: PeerConnected =>
            Behaviors.same
        }
        .receiveSignal(onPostStop)

      def started(discovery: Discovery): Behavior[Command] = Behaviors.withTimers { timers =>
        protocols = discovery._1.feeds.map(feed => status.of(feed.protocol))
        enrolling = protocols
        timers.startTimerWithFixedDelay(CheckEnrolment, EnrolmentCheckPeriod)
        timers.startSingleTimer(EnrolmentOverdue, EnrolmentGrace)
        timers.startTimerWithFixedDelay(LogStatus, StatusLogPeriod)
        running(discovery, timers)
      }

      // Discovery service running; can serve live nodes.
      def running(discovery: Discovery, timers: TimerScheduler[Command]): Behavior[Command] = Behaviors
        .receiveMessage[Command] {
          case GetDiscoveredNodesInfoReq(replyTo) =>
            sendDiscoveredNodesInfo(Some(discovery._1), replyTo)
            Behaviors.same

          case GetRandomNodeInfoReq(replyTo) =>
            peersWanted = true
            sendRandomNodeInfo(discovery._2, replyTo)
            Behaviors.same

          case Start =>
            Behaviors.same

          case DnsNodesFound(nodes) =>
            enrollDnsNodes(discovery._1, acceptDnsNodes(nodes))
            Behaviors.same

          case Stop =>
            ctx.log.info("Stopping peer discovery...")
            timers.cancelAll()
            stopDnsWalk()
            stopDiscoveryService()
            stopping()

          case OperatorPeers(nodeIds) =>
            operatorPeers.set(nodeIds)
            Behaviors.same

          case PeerConnected(nodeId) =>
            discovery._1
              .connected(nodeId)
              .handleErrorWith(ex => IO(log.warn("Discovery cannot remember a peer", ex)))
              .unsafeRunAndForget()(using runtime)
            Behaviors.same

          case CheckEnrolment =>
            checkEnrolment(timers)
            Behaviors.same

          case EnrolmentOverdue =>
            warnNotEnrolled()
            Behaviors.same

          case LogStatus =>
            logStatus()
            Behaviors.same

          case _: StartAttempt | _: StopAttempt =>
            Behaviors.same
        }
        .receiveSignal(onPostStop)

      // Either stop was requested before start completed, or the running service is being shut down.
      def stopping(): Behavior[Command] = Behaviors
        .receiveMessage[Command] {
          case GetDiscoveredNodesInfoReq(replyTo) =>
            sendDiscoveredNodesInfo(None, replyTo)
            Behaviors.same

          case GetRandomNodeInfoReq(_) =>
            Behaviors.same

          case OperatorPeers(nodeIds) =>
            operatorPeers.set(nodeIds)
            Behaviors.same

          case Start | Stop | _: Tick | _: PeerConnected =>
            Behaviors.same

          case DnsNodesFound(nodes) =>
            acceptDnsNodes(nodes)
            Behaviors.same

          case StartAttempt(Right(_)) =>
            // Start completed just as we were stopping — immediately stop the newly started service.
            ctx.log.info("Peer discovery started, now stopping...")
            stopDiscoveryService()
            Behaviors.same

          case StartAttempt(Left(ex)) =>
            ctx.log.warn(
              "Failed to start peer discovery while stopping; discovery will remain disabled.",
              ex
            )
            init()

          case StopAttempt(Right(_)) =>
            ctx.log.info("Peer discovery stopped.")
            init()

          case StopAttempt(Left(ex)) =>
            ctx.log.error("Failed to stop peer discovery.", ex)
            init()
        }
        .receiveSignal(onPostStop)

      init()
    }

  private def formatNodeForLogs(node: Node): String =
    val id = Hex.toHexString(node.id.take(6).toArray)
    // The TCP port of a discovery-only node is 0; the UDP port is the one that matters there.
    val port = if node.tcpPort == 0 then node.udpPort else node.tcpPort
    s"${com.chipprbots.ethereum.network.getHostName(node.addr)}:$port/$id"
