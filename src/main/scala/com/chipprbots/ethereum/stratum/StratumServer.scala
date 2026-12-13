package com.chipprbots.ethereum.stratum

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

import org.apache.pekko.Done
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.IgnoreComplete
import org.apache.pekko.stream.KillSwitches
import org.apache.pekko.stream.scaladsl.Flow
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.stream.scaladsl.Tcp
import org.apache.pekko.util.ByteString

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.Failure
import scala.util.Success
import scala.util.Try

import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.stratum.StratumMetrics.ConnectionOutcome
import com.chipprbots.ethereum.tls.ListenerId
import com.chipprbots.ethereum.tls.TlsServerContext
import com.chipprbots.ethereum.tls.TlsServerEngine

/** The connections a node holds, over all its stratum listeners and from each remote IP address (`max-connections`,
  * `max-connections-per-ip`). A connection is admitted with [[tryAcquire]] and let go with [[release]] once it ends. An
  * address is counted as the abuse policy scores it ([[AbusePolicy.subject]]): an IPv6 address by its /64, so that a
  * client cannot hold `max-connections-per-ip` from each address of its /64.
  */
final class ConnectionLimits(maxConnections: Int, maxPerIp: Int):
  private val total = new AtomicInteger(0)
  private val perIp = new ConcurrentHashMap[InetAddress, AtomicInteger]()

  /** Admits a connection from `ip`, or refuses it where either limit is reached. */
  def tryAcquire(ip: InetAddress): Boolean = acquire(ip) == ConnectionLimits.Admission.Admitted

  /** Admits a connection from `ip`, or says which limit refused it. */
  def acquire(address: InetAddress): ConnectionLimits.Admission =
    val ip = AbusePolicy.subject(address)
    if total.incrementAndGet() > maxConnections then
      total.decrementAndGet()
      ConnectionLimits.Admission.NodeFull
    else
      var admitted = false
      perIp.compute(
        ip,
        (_, held) =>
          val count = Option(held).getOrElse(new AtomicInteger(0))
          if count.get() < maxPerIp then
            count.incrementAndGet()
            admitted = true
          // an address holding nothing keeps no entry
          if count.get() == 0 then null else count
      )
      if !admitted then total.decrementAndGet()
      if admitted then ConnectionLimits.Admission.Admitted else ConnectionLimits.Admission.AddressFull

  def release(address: InetAddress): Unit =
    perIp.computeIfPresent(
      AbusePolicy.subject(address),
      (_, count) => if count.decrementAndGet() <= 0 then null else count
    )
    total.decrementAndGet()
    ()

  def open: Int = total.get()

object ConnectionLimits:
  enum Admission:
    case Admitted

    /** `max-connections`: the node's capacity, never held against the address. */
    case NodeFull

    /** `max-connections-per-ip`: counted by the abuse policy. */
    case AddressFull

/** The stratum server (spec 031 S3, research R-06, R-14): each listener of `fukuii.mining.stratum.listeners` bound with
  * `Tcp().bind`, or with `Tcp().bindWithTls` and the listener's TLS context (whose material the node's reload loop
  * swaps), and each connection handled by [[StratumConnection.flow]].
  *
  * A connection from an address the abuse policy bans is closed as it opens, and counted `refused_ban` (S6). A
  * connection over `max-connections` or `max-connections-per-ip` is closed as it opens, and counted `refused_limit`;
  * one over `max-connections-per-ip` is also reported to the abuse policy. A TLS connection is counted `accepted` once
  * its first bytes are decrypted, and `refused_tls` when it ends before that (its handshake failed, or the client left
  * during it). A TLS failure is also reported as the node's other TLS listeners report one (FR-017).
  *
  * Every socket has TCP keepalive on, so a miner that vanished without closing (half-open) is found even while jobs are
  * pushed to it, which reset its idle timeout. [[stop]] unbinds the listeners and then ends every connection open.
  *
  * @param tls
  *   the TLS context of each listener whose TLS is on, by its index
  * @param afterBind
  *   run once every listener is bound, before the start completes: a test's hold on a start mid-bind
  */
final class StratumServer(
    config: StratumConfig,
    tls: Map[Int, TlsServerContext],
    connection: StratumConnection.Deps,
    afterBind: () => Future[Unit] = () => Future.unit
)(using system: ActorSystem):

  private val log = LoggerFactory.getLogger(classOf[StratumServer])
  private given ExecutionContext = system.dispatcher

  val limits = new ConnectionLimits(config.maxConnections, config.maxConnectionsPerIp)

  // the listeners bound, handed from the start to the stop: whichever takes them (getAndSet) unbinds them, once
  private val bindings = new java.util.concurrent.atomic.AtomicReference[Seq[Tcp.ServerBinding]](Nil)
  // guarded by this: whether the server was started and stopped, and the start's future, which a stop waits for
  private var started = false
  private var stopped = false
  private var starting: Option[Future[Seq[Tcp.ServerBinding]]] = None
  // ends every connection's flow at stop
  private val connections = KillSwitches.shared("stratum-connections")

  /** Binds every listener; the future fails with the first that cannot bind, after the others are unbound. A server
    * starts once: a second start fails. A server stopped already fails the start at once, with
    * [[StratumServer.StoppedWhileStarting]], binding nothing; a [[stop]] while the listeners bind wins: the start
    * unbinds what it bound and fails with it, so no listener outlives the stop (B-897).
    */
  def start(): Future[Seq[Tcp.ServerBinding]] =
    synchronized {
      if stopped then Future.failed(StratumServer.StoppedWhileStarting())
      else if started then Future.failed(new IllegalStateException("The stratum server is already started"))
      else
        started = true
        // the binds only begin here; the future is recorded before any stop can read it
        val running = bindAll()
        starting = Some(running)
        running
    }

  private def bindAll(): Future[Seq[Tcp.ServerBinding]] =
    val attempts = config.listeners.map(bind)
    Future.sequence(attempts.map(_.transform(Success(_)))).flatMap { results =>
      val bound = results.collect { case Success(binding) => binding }
      results.collectFirst { case Failure(e) => e } match
        case Some(failure) =>
          Future.traverse(bound)(_.unbind()).transformWith(_ => Future.failed(failure))
        case None =>
          afterBind().transformWith { _ =>
            // published, then the stop checked: a stop sets its flag (under the lock), then takes the bindings only
            // once this future has settled, so a stop that came meanwhile is seen here and the start unbinds them
            bindings.set(bound)
            if !synchronized(stopped) then Future.successful(bound)
            else
              val taken = bindings.getAndSet(Nil)
              Future
                .traverse(taken)(_.unbind())
                .transformWith { _ =>
                  config.listeners.foreach(l => StratumMetrics.listenerUp(label(l), up = false))
                  Future.failed(StratumServer.StoppedWhileStarting())
                }
          }
    }

  /** Unbinds every listener, then ends every connection open (each session unwatches its coinbase as it stops). A start
    * still binding is waited for first, so once this completes no listener of the server is bound and its ports are
    * free (B-897: a fence then an unfence binds a new server on them).
    */
  def stop(): Future[Done] =
    val inFlight = synchronized {
      stopped = true
      starting
    }
    inFlight
      .fold(Future.unit)(_.transform(_ => Success(())))
      .flatMap { _ =>
        val bound = bindings.getAndSet(Nil)
        // the connections end even where an unbind fails; the failure is then the stop's
        Future.traverse(bound)(binding => binding.unbind()).transformWith { unbound =>
          config.listeners.foreach(l => StratumMetrics.listenerUp(label(l), up = false))
          connections.shutdown()
          Future.fromTry(unbound.map(_ => Done))
        }
      }

  private def label(l: StratumListener): String = s"${l.interface}:${l.port}"

  private def bind(l: StratumListener): Future[Tcp.ServerBinding] =
    val context = tls.get(l.index)
    val incoming = context match
      case Some(ctx) =>
        Tcp(system).bindWithTls(
          l.interface,
          l.port,
          () => TlsServerEngine.newEngine(ctx),
          backlog = l.backlog,
          options = StratumServer.SocketOptions,
          idleTimeout = scala.concurrent.duration.Duration.Inf,
          verifySession = _ => Success(()),
          closing = IgnoreComplete
        )
      case None =>
        Tcp(system).bind(l.interface, l.port, l.backlog, StratumServer.SocketOptions)
    val binding = incoming
      .to(Sink.foreach(accept(_, l, context.isDefined)))
      .run()
    binding.onComplete {
      case Success(b) =>
        StratumMetrics.listenerUp(label(l), up = true)
        log.info(
          s"Stratum listener ${l.index} bound to ${b.localAddress} (${if context.isDefined then "TLS" else "plaintext"}, " +
            s"${l.dialects.map(_.label).toSeq.sorted.mkString(", ")})"
        )
      case Failure(e) =>
        StratumMetrics.listenerUp(label(l), up = false)
        log.error(s"Stratum listener ${l.index} cannot bind ${l.interface}:${l.port}: ${e.getMessage}")
    }
    binding

  // never throws: an exception here would end the listener's accept stream while its gauge still says up
  private def accept(incoming: Tcp.IncomingConnection, l: StratumListener, tlsOn: Boolean): Unit =
    val remote = incoming.remoteAddress
    val ip = remote.getAddress
    def refuse(outcome: ConnectionOutcome, why: String): Unit =
      StratumMetrics.connection(outcome)
      log.debug(s"Stratum connection from $remote refused: $why")
      Try(incoming.handleWith(StratumServer.Refuse)).failed.foreach(e =>
        log.warn(s"Stratum connection from $remote could not be refused: ${e.getClass.getSimpleName}: ${e.getMessage}")
      )
    // the policy's calls are lookups and counts under its lock: they do not throw
    lazy val admission = limits.acquire(ip)
    // drained by the operator (S8): no new connection, and no strike against the address
    if connection.draining() then refuse(ConnectionOutcome.RefusedDrain, "the service is drained")
    else if connection.abuse.bannedIp(ip).isDefined then refuse(ConnectionOutcome.RefusedBan, "the address is banned")
    else if admission != ConnectionLimits.Admission.Admitted then
      if admission == ConnectionLimits.Admission.AddressFull then connection.abuse.onConnectionRefused(ip): Unit
      refuse(ConnectionOutcome.RefusedLimit, "a connection limit is reached")
    else
      if !tlsOn then StratumMetrics.connection(ConnectionOutcome.Accepted)
      // a TLS connection's first decrypted bytes: its handshake succeeded
      val decrypted = new java.util.concurrent.atomic.AtomicBoolean(!tlsOn)
      Try(incoming.handleWith(handler(remote, l, decrypted))) match
        case Success(done) =>
          done.onComplete { result =>
            limits.release(ip)
            ended(remote, decrypted.get, result.failed.toOption)
          }
        case Failure(e) =>
          limits.release(ip)
          log.warn(s"Stratum connection from $remote could not be served: ${e.getClass.getSimpleName}: ${e.getMessage}")

  // the connection's flow, with its end as the materialized value; a TLS one counted accepted at its first bytes
  private def handler(
      remote: InetSocketAddress,
      l: StratumListener,
      decrypted: java.util.concurrent.atomic.AtomicBoolean
  ): Flow[ByteString, ByteString, Future[Done]] =
    val deps = StratumServer.listenerDeps(connection, l)
    val counted = Flow[ByteString].map { bytes =>
      if !decrypted.getAndSet(true) then StratumMetrics.connection(ConnectionOutcome.Accepted)
      bytes
    }
    // the kill switch after the session: its shutdown cancels the session stage too, so a session blocked on a miner
    // that does not read ends at stop, not at its idle timeout
    counted
      .via(StratumConnection.flow(deps, remote))
      .via(connections.flow[ByteString])
      .watchTermination()((_, done) => done)

  // a TLS connection that ended before any byte was decrypted never completed its handshake: refused_tls, and a TLS
  // failure is reported as the node's other TLS listeners report one (FR-017)
  private def ended(remote: InetSocketAddress, decrypted: Boolean, failure: Option[Throwable]): Unit =
    if !decrypted then StratumMetrics.connection(ConnectionOutcome.RefusedTls)
    failure match
      case Some(e) if StratumServer.isTls(e) =>
        val _ = TlsServerEngine.reportFailure(ListenerId.Stratum, Some(remote), e)
      case Some(e) => log.debug(s"Stratum connection from $remote ended: ${e.getClass.getSimpleName}: ${e.getMessage}")
      case None    => ()

object StratumServer:

  /** The failure of a start that a [[StratumServer.stop]] overtook while its listeners bound: they were unbound. */
  final class StoppedWhileStarting
      extends IllegalStateException("the stratum server was stopped while its listeners bound: they are unbound")

  /** A listener's connection deps: its own dialects, and its own share difficulty floor where it sets one
    * (`listeners[i].min-share-difficulty`, S5). The rest is the node's: the extranonce allocator, the abuse policy and
    * the statistics are copied by reference, so every listener's sessions share them.
    */
  def listenerDeps(connection: StratumConnection.Deps, l: StratumListener): StratumConnection.Deps =
    connection.copy(settings =
      connection.settings.copy(
        dialects = l.dialects,
        minShareDifficulty = l.minShareDifficulty.getOrElse(connection.settings.minShareDifficulty)
      )
    )

  /** TCP keepalive on every stratum socket: a half-open miner is found even while pushes reset its idle timeout. */
  val SocketOptions: List[org.apache.pekko.io.Inet.SocketOption] = List(org.apache.pekko.io.Tcp.SO.KeepAlive(true))

  /** The flow of a refused connection: it reads nothing and closes at once. */
  val Refuse: Flow[ByteString, ByteString, NotUsed] = Flow.fromSinkAndSourceCoupled(Sink.cancelled, Source.empty)

  private def isTls(failure: Throwable): Boolean =
    Iterator.iterate(failure)(_.getCause).takeWhile(_ != null).take(16).exists(_.isInstanceOf[SSLException])
