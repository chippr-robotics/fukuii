package com.chipprbots.ethereum.network.discovery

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
import cats.effect.std.Queue
import cats.effect.unsafe.IORuntime
import cats.syntax.parallel.*

import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.util.Failure
import scala.util.Success

import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.ethereum.Node as ENode
import com.chipprbots.scalanet.discovery.ethereum.RejectReason
import com.chipprbots.scalanet.discovery.ethereum.v4
import org.bouncycastle.util.encoders.Hex
import scodec.bits.BitVector

import com.chipprbots.ethereum.db.storage.KnownNodesStorage

object PeerDiscoveryManager:

  // Buffer of random candidates, filled by the single [[RandomNodeFeeder]] and drained by GetRandomNodeInfoReq.
  private type RandomNodes = Queue[IO, Node]
  private type Discovery = (v4.DiscoveryService, RandomNodes)

  sealed trait Command
  case object Start extends Command
  case object Stop extends Command
  final private case class StartAttempt(result: Either[Throwable, (Discovery, IO[Unit])]) extends Command
  final private case class StopAttempt(result: Either[Throwable, Unit]) extends Command
  final private case class DnsNodesFound(nodes: Set[Node]) extends Command
  final case class GetDiscoveredNodesInfoReq(replyTo: ActorRef[DiscoveredNodesInfo]) extends Command
  final case class GetRandomNodeInfoReq(replyTo: ActorRef[RandomNodeInfo]) extends Command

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
      discoveryServiceResource: Resource[IO, v4.DiscoveryService],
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

      val discoveryResources: Resource[IO, (v4.DiscoveryService, RandomNodes)] = for
        service <- discoveryServiceResource
        randomNodes <- Resource.eval(Queue.bounded[IO, Node](math.max(1, randomNodeBufferSize)))
        // ONE feeder per running service, cancelled with it (task #52). It used to be a stream compiled afresh by every
        // GetRandomNodeInfoReq, i.e. one full Kademlia lookup per request with no bound on how many ran at once.
        // IO.defer: a fresh lookup per round, not one captured IO reused forever (PR #1090).
        _ <- RandomNodeFeeder
          .supervised(
            lookup = IO.defer(service.getRandomNodes).map(_.flatMap(toNode).filter(n => n.id != localNodeId)),
            offer = randomNodes.offer
          )
          .background
      yield (service, randomNodes)

      // EIP-1459 candidates found so far by the background DNS walk, and how to cancel that walk. Actor-confined plain
      // vars (P10): the walk's threads only send DnsNodesFound, they never touch these.
      var dnsNodes: Set[Node] = Set.empty
      var cancelDnsWalk: Option[() => Future[Unit]] = None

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
              nodes => IO(self ! DnsNodesFound(nodes))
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
      def enrollDnsNodes(service: v4.DiscoveryService, nodes: Set[Node]): Unit =
        if nodes.nonEmpty then
          given IORuntime = runtime
          nodes.toList
            .parTraverse(node => service.addNode(toENode(node)).attempt)
            .unsafeToFuture()
            .onComplete {
              case Success(results) =>
                val failed = results.count(_.isLeft)
                if failed > 0 then
                  log.debug("{} of {} DNS node(s) could not be added to discovery", failed, results.size)
              case Failure(ex) => log.warn("Failed to add DNS nodes to discovery: {}", ex.getMessage)
            }(using runtime.compute)

      // The allocated service's release, run exactly once: by Stop, or by PostStop when the actor is stopped without a
      // Stop (its parent or the actor system stopping it). Without the PostStop path a stopped manager left the service
      // and its random-node feeder fiber running for the life of the JVM. Both sides set their own flag, then check the
      // other's, and take the release with getAndSet, so an allocation that finishes as the actor stops is still released.
      val heldRelease = new AtomicReference[Option[IO[Unit]]](None)
      val actorStopped = new AtomicBoolean(false)

      def takeRelease(): IO[Unit] = heldRelease.getAndSet(None).getOrElse(IO.unit)

      def releaseAfterStop(): Unit =
        takeRelease()
          .handleErrorWith(ex => IO(log.warn("Failed to release peer discovery after the manager stopped", ex)))
          .unsafeRunAndForget()(using runtime)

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
          .unsafeToFuture()
          .onComplete {
            case Failure(ex) => ctx.self ! StopAttempt(Left(ex))
            case Success(_)  => ctx.self ! StopAttempt(Right(()))
          }(using runtime.compute)

      def sendDiscoveredNodesInfo(
          maybeService: Option[v4.DiscoveryService],
          replyTo: ActorRef[DiscoveredNodesInfo]
      ): Unit =
        given IORuntime = runtime
        // Snapshot on the actor thread: the IO below runs later, on another one. DNS nodes are bootstrap-like, so
        // they are served exactly when the bootstrap nodes are.
        val dnsCandidates: Set[Node] = if discoveryConfig.reuseKnownNodes then dnsNodes else Set.empty
        val task: IO[DiscoveredNodesInfo] =
          val base: IO[Set[Node]] = maybeService.fold(IO.pure(Set.empty[Node])) {
            _.getNodes.map(_.flatMap(toNode))
          }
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
          randomNodes: RandomNodes,
          replyTo: ActorRef[RandomNodeInfo]
      ): Unit =
        given IORuntime = runtime
        val task: IO[Option[RandomNodeInfo]] =
          // Queue.take is cancel-safe: a request that times out loses no node.
          randomNodes.take.map(Option(_)).timeoutTo(RandomNodeWait, IO.pure(None)).flatMap {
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

      def checkEnrolment(timers: TimerScheduler[Command]): Unit =
        val table = status.v4.table
        if table.bootnodesAnswered > 0 then
          timers.cancel(CheckEnrolment)
          timers.cancel(EnrolmentOverdue)
          log.info(
            "Discovery enrolled: protocol=v4 bootnodesAnswered={} bootnodes={}",
            table.bootnodesAnswered,
            table.bootnodes
          )

      def warnNotEnrolled(): Unit =
        val bootnodes = discoveryConfig.bootstrapNodes.toList
        // The answer may have come since the last look at it.
        if bootnodes.nonEmpty && status.v4.table.bootnodesAnswered == 0 then
          val names = bootnodes.take(MaxNodesInLog).map(formatNodeForLogs).mkString(", ")
          val more = if bootnodes.size > MaxNodesInLog then s" and ${bootnodes.size - MaxNodesInLog} more" else ""
          log.warn(
            "No bootstrap node answered within {}: protocols=v4 bootnodes=[{}{}]. Check that UDP is not blocked.",
            EnrolmentGrace,
            names,
            more
          )

      def logStatus(): Unit =
        if peersWanted then
          val table = status.v4.table
          log.info(
            "Discovery status: protocol=v4 nodes={} live={} withEth={} discoveryOnly={} lookups={} found={} rejected=[{}]",
            table.nodes,
            table.live,
            table.withEth,
            table.withoutTcp,
            status.v4.lookups,
            status.v4.nodesFound,
            RejectReason.values.map(r => s"${r.label}=${status.v4.rejected(r)}").mkString(" ")
          )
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

          case _: StartAttempt | _: StopAttempt | _: Tick =>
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

          case _: StopAttempt | _: Tick =>
            Behaviors.same
        }
        .receiveSignal(onPostStop)

      def started(discovery: Discovery): Behavior[Command] = Behaviors.withTimers { timers =>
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

          case Start | Stop | _: Tick =>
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

  /** The node as a candidate to dial; None if it has no TCP port. */
  private def toNode(enode: ENode): Option[Node] =
    enode.address.tcpPort.map { tcpPort =>
      Node(
        id = ByteString(enode.id.value.toByteArray),
        addr = enode.address.ip,
        tcpPort = tcpPort,
        udpPort = enode.address.udpPort
      )
    }

  private def toENode(node: Node): ENode =
    ENode(
      id = PublicKey(BitVector(node.id.toArray[Byte])),
      address = ENode.Address(ip = node.addr, udpPort = node.udpPort, tcpPort = node.tcpPort)
    )

  private def formatNodeForLogs(node: Node): String =
    val id = Hex.toHexString(node.id.take(6).toArray)
    // The TCP port of a discovery-only node is 0; the UDP port is the one that matters there.
    val port = if node.tcpPort == 0 then node.udpPort else node.tcpPort
    s"${com.chipprbots.ethereum.network.getHostName(node.addr)}:$port/$id"
