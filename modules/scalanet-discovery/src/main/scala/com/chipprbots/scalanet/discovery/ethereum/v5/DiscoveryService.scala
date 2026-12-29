package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{InetAddress, InetSocketAddress}

import scala.collection.immutable.VectorMap
import scala.concurrent.duration.*
import scala.util.Random
import scala.util.control.NonFatal

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.std.{Queue, Supervisor}
import cats.effect.std.unsafe.BoundedQueue
import cats.effect.syntax.all.concurrentParTraverseOps
import cats.syntax.all.*
import com.chipprbots.scalanet.discovery.ethereum.{DiscoveryStats, RejectReason}
import com.chipprbots.scalanet.peergroup.InetAddressOps.*
import com.typesafe.scalalogging.LazyLogging
import scodec.bits.ByteVector

/** Finds nodes over discv5: enrols with the starting points, keeps the [[NodeTable]] checked, and looks up nodes when
  * asked to.
  */
trait DiscoveryService:

  /** Look up a random target. Returns the nodes this turned up, those it started from, and those that came to us in
    * other ways since the last time. So a node we know is returned again and again, or it could not be dialled again.
    * Their records are checked, but nobody may be there. Waits for enrolment to finish; enrols again if no node is left
    * to ask.
    */
  def lookup: IO[Vector[Contact]]

  /** The nodes we know. */
  def nodes: IO[Vector[Contact]]

  /** Nodes found elsewhere, which may or may not speak discv5. They are asked one after the other, at a fixed rate, and
    * those that answer are used. Does not wait; if too many are waiting already, the rest is left out.
    */
  def offer(nodes: Vector[Contact], source: NodeTable.Source): IO[Unit]

  /** A node shook hands with us from this address. For the network thread: never blocks. False if there are too many.
    */
  def arrived(node: Contact, observed: InetSocketAddress): Boolean

object DiscoveryService extends LazyLogging:

  /** @param bootstrap
    *   the nodes to enrol with
    * @param known
    *   nodes of the last run: asked if no bootstrap node answers, else offered like nodes found elsewhere
    */
  final case class StartingPoints(bootstrap: Vector[Contact], known: Vector[Contact] = Vector.empty)

  /** What the service needs to be told of the rest of the node.
    *
    * @param ofOurChain
    *   those of these nodes whose record says that they are of our chain. It may read from disk.
    * @param isBlocked
    *   addresses the operator does not want to talk to
    * @param onLive
    *   called with a node that has just answered a PING at the address in its record, so that it can be given to others
    */
  final case class Environment(
      ofOurChain: Vector[Contact] => IO[Vector[Contact]] = _ => IO.pure(Vector.empty),
      isBlocked: InetAddress => Boolean = _ => false,
      onLive: Contact => Unit = _ => ()
  )

  /** How often to enrol again and look ourselves up, as in go-ethereum. */
  val RefreshInterval: FiniteDuration = 30.minutes

  /** How often to ask a node that was found elsewhere. */
  val OfferInterval: FiniteDuration = 500.millis

  /** How long not to ask such a node again. */
  val OfferMemory: FiniteDuration = 1.hour

  /** The most nodes of our own chain to remember as starting points of lookups. */
  val MaxOurs: Int = 64

  /** The most of them in one /24, addresses of the local network exempt. */
  val MaxOursPerNetwork: Int = 8

  /** Requests in a row without an answer after which one of them is forgotten. */
  val MaxOursFailures: Int = 3

  private[v5] val MaxOffers: Int = 256
  private[v5] val MaxOffersRemembered: Int = 4096
  private[v5] val MaxArrivals: Int = 256
  private[v5] val MaxUnreported: Int = 1024
  private val EnrolParallelism = 16

  /** The longest sleep between two looks at what has to be checked: a new node may be due before that. */
  private val MaxCheckPause = 1.second

  def apply(
      localNodeId: NodeId,
      network: DiscoveryNetwork,
      start: StartingPoints,
      environment: Environment = Environment(),
      stats: DiscoveryStats = new DiscoveryStats,
      random: Random = new Random(new java.security.SecureRandom)
  ): Resource[IO, DiscoveryService] =
    for
      _ <- Resource.eval(IO(stats.publish(DiscoveryStats.Table.Empty)))
      state <- Resource.eval(Ref[IO].of(State(NodeTable.empty(localNodeId))))
      enrolled <- Resource.eval(Deferred[IO, Unit])
      arrivals <- Resource.eval(Queue.unsafeBounded[IO, (Contact, InetSocketAddress)](MaxArrivals))
      // Cancels the checks under way when the service is released.
      checks <- Supervisor[IO](await = false)
      service = new Impl(localNodeId, network, start, environment, stats, random, state, enrolled, arrivals, checks)
      _ <- List(service.enrolAndRefresh, service.keepChecking, service.takeOffers, service.takeArrivals)
        .traverse_(_.background)
    yield service

  /** A node of our own chain that has answered us.
    *
    * @param failures
    *   requests in a row without an answer
    */
  final private[v5] case class Ours(contact: Contact, failures: Int = 0)

  final private[v5] case class Offer(contact: Contact, source: NodeTable.Source)

  /** @param ours
    *   nodes of our own chain, whether or not the table has room for them. The next lookup starts with the first ones.
    * @param preferred
    *   offers of nodes of our own chain, which go first
    * @param others
    *   the other offers
    * @param offered
    *   when a node was last asked because of an offer
    * @param unreported
    *   nodes to return with the next lookup
    */
  final private[v5] case class State(
      table: NodeTable,
      ours: Vector[Ours] = Vector.empty,
      preferred: Vector[Offer] = Vector.empty,
      others: Vector[Offer] = Vector.empty,
      offered: Map[NodeId, Long] = Map.empty,
      unreported: Vector[Contact] = Vector.empty,
      bootstrapAnswered: Set[NodeId] = Set.empty
  ):
    /** One of our chain that answered. A new one does not push out another. */
    def withOurs(contact: Contact): State =
      val (same, others) = ours.partition(_.contact.id == contact.id)
      def hasRoom = SourceNetwork.withoutScope(contact.address.ip).isLAN ||
        others.count(o =>
          SourceNetwork.slash24(o.contact.address.ip) == SourceNetwork.slash24(contact.address.ip)
        ) < MaxOursPerNetwork
      if same.nonEmpty then copy(ours = ours.map(o => if o.contact.id == contact.id then Ours(contact) else o))
      else if others.size < MaxOurs && hasRoom then copy(ours = ours :+ Ours(contact))
      else this

    /** What came of a request to a node, if it is one of ours. */
    def withOursAnswer(id: NodeId, answered: Boolean): State =
      copy(ours = ours.flatMap { o =>
        if o.contact.id != id then Some(o)
        else if answered then Some(o.copy(failures = 0))
        else Option.when(o.failures + 1 < MaxOursFailures)(o.copy(failures = o.failures + 1))
      })

    def report(contacts: Vector[Contact]): State =
      copy(unreported = (unreported ++ contacts).takeRight(MaxUnreported))

    def withOffers(preferredOffers: Vector[Offer], otherOffers: Vector[Offer], now: Long): State =
      val waiting = (preferred ++ others).map(_.contact.id).toSet
      def fresh(offers: Vector[Offer]) = offers.distinctBy(_.contact.id).filter { o =>
        val id = o.contact.id
        !waiting(id) && !offered.get(id).exists(now - _ < OfferMemory.toNanos)
      }
      copy(
        preferred = (preferred ++ fresh(preferredOffers)).take(MaxOffers),
        others = (others ++ fresh(otherOffers)).take(MaxOffers)
      )

    def takeOffer(now: Long): (State, Option[Offer]) =
      (preferred ++ others).headOption match
        case None => (this, None)
        case Some(offer) =>
          val remembered =
            if offered.size < MaxOffersRemembered then offered
            else offered.toVector.sortBy(_._2 - now).drop(MaxOffersRemembered / 4).toMap
          val rest = copy(offered = remembered.updated(offer.contact.id, now))
          val next =
            if preferred.nonEmpty then rest.copy(preferred = preferred.tail) else rest.copy(others = others.tail)
          (next, Some(offer))

  final private class Impl(
      localNodeId: NodeId,
      network: DiscoveryNetwork,
      start: StartingPoints,
      environment: Environment,
      stats: DiscoveryStats,
      random: Random,
      state: Ref[IO, State],
      enrolled: Deferred[IO, Unit],
      arrivals: BoundedQueue[IO, (Contact, InetSocketAddress)],
      checks: Supervisor[IO]
  ) extends DiscoveryService:
    import environment.*

    private val now: IO[Long] = IO.monotonic.map(_.toNanos)

    override def lookup: IO[Vector[Contact]] =
      for
        _ <- enrolled.get
        _ <- state.get.map(s => s.table.size == 0 && s.ours.isEmpty).ifM(enrol, IO.unit)
        target <- IO(NodeId(ByteVector.view(random.nextBytes(NodeId.Size))))
        found <- lookUp(target)
        others <- state.modify(s => (s.copy(unreported = Vector.empty), s.unreported))
      yield newestOfEach(others ++ found).filterNot(isBlocked)

    override def nodes: IO[Vector[Contact]] =
      state.get.map(s => (s.table.entries.map(_.contact) ++ s.ours.map(_.contact)).distinctBy(_.id))

    override def offer(nodes: Vector[Contact], source: NodeTable.Source): IO[Unit] =
      for
        time <- now
        before <- state.get
        usable = nodes.filterNot(c => c.id == localNodeId || isBlocked(c) || before.ours.exists(_.contact.id == c.id))
        // A node from a list for our chain, or one of our chain by its record.
        ours <- if source == NodeTable.Source.Published then IO.pure(usable) else ofOurChain(usable)
        oursIds = ours.map(_.id).toSet
        (preferred, others) = usable.map(Offer(_, source)).partition(o => oursIds(o.contact.id))
        // The table has its own checks; nodes of our chain are too few to wait for them.
        _ <- state.update(_.withOffers(preferred, others.filterNot(o => before.table.contains(o.contact.id)), time))
      yield ()

    override def arrived(node: Contact, observed: InetSocketAddress): Boolean =
      arrivals.unsafeTryOffer((node, observed))

    /** Each node once, with its newest record. */
    private def newestOfEach(contacts: Vector[Contact]): Vector[Contact] =
      contacts
        .foldLeft(VectorMap.empty[NodeId, Contact]) { (all, c) =>
          if all.get(c.id).exists(known => !c.isNewerThan(known)) then all else all.updated(c.id, c)
        }
        .values
        .toVector

    private def isBlocked(contact: Contact): Boolean = environment.isBlocked(contact.address.ip)

    // ---- Loops --------------------------------------------------------------

    /** Repeat for ever. A failure is a bug, but not one to stop discovery for. */
    private def forever(name: String)(step: IO[Unit]): IO[Unit] =
      step.handleErrorWith { ex =>
        IO(logger.error(s"discv5 $name failed; going on", ex)) >> IO.sleep(1.second)
      }.foreverM

    def enrolAndRefresh: IO[Unit] =
      val first = enrol
        .handleErrorWith(ex => IO(logger.error("discv5 enrolment failed", ex))) >> enrolled.complete(())
      first >> state.get.flatMap(s =>
        // If they were asked already, there is no point in asking again.
        offer(start.known, NodeTable.Source.Configured).whenA(s.bootstrapAnswered.nonEmpty)
      ) >> forever("refresh")(IO.sleep(RefreshInterval) >> enrol)

    def keepChecking: IO[Unit] = forever("node check") {
      for
        time <- now
        (due, next) <- state.modify { s =>
          val (table, contacts) = s.table.takeDue(time, random)
          (s.copy(table = table), (contacts, table.nextDueAt))
        }
        _ <- due.traverse_(contact => checks.supervise(check(contact)))
        _ <- IO.sleep(next.fold(MaxCheckPause)(at => (at - time).nanos.max(1.milli).min(MaxCheckPause)))
      yield ()
    }

    def takeOffers: IO[Unit] = forever("offer") {
      for
        _ <- IO.sleep(OfferInterval)
        time <- now
        next <- state.modify(_.takeOffer(time))
        // Not waited for, so that silent nodes do not slow this down.
        _ <- next.traverse_(offer => checks.supervise(ask(offer.contact, offer.source).handleErrorWith(logFailure)))
      yield ()
    }

    /** Those that come before enrolment is done wait for it, or they could fill the table before we find any others. */
    def takeArrivals: IO[Unit] = enrolled.get >> forever("arrival") {
      arrivals.take.flatMap { case (node, observed) =>
        for
          known <- state.get.map(_.table.contains(node.id))
          added <- if isBlocked(node) then IO.pure(false) else add(node, NodeTable.Source.Inbound(observed))
          // It is there, at that address: worth a request even if the table has no room for it.
          ours <- if added then ofOurChain(Vector(node)) else IO.pure(Vector.empty)
          _ <- ours.traverse_(addOurs(_, NodeTable.Source.Inbound(observed)))
          _ <- state.update(_.report(Vector(node))).whenA(added && !known)
        yield ()
      }
    }

    private def logFailure(ex: Throwable): IO[Unit] = IO(logger.error("discv5 request failed", ex))

    // ---- Enrolment ----------------------------------------------------------

    private def enrol: IO[Unit] =
      def askAll(nodes: Vector[Contact]): IO[Boolean] =
        nodes
          .filterNot(c => c.id == localNodeId || isBlocked(c))
          .parTraverseN(EnrolParallelism)(c => ask(c, NodeTable.Source.Configured))
          .map(_.exists(identity))
      for
        answered <- askAll(start.bootstrap)
        _ <- if answered then IO.unit else askAll(start.known)
        found <- lookUp(localNodeId)
        _ <- state.update(_.report(found))
      yield ()

    /** Ask a node for its record, and use it if it answers. It stays at the address where it answered, whatever the
      * record says.
      */
    private def ask(contact: Contact, source: NodeTable.Source): IO[Boolean] =
      network.requestEnr(contact).flatMap {
        case CallResult.NoAnswer | CallResult.NotSent => IO.pure(false)
        case CallResult.Answered(fetched) =>
          val node = withRecord(contact, fetched)
          for
            _ <- add(node, source)
            ours <- ofOurChain(Vector(node))
            isBootstrap = start.bootstrap.exists(_.id == node.id)
            _ <- ours.traverse_(addOurs(_, source))
            _ <- state.update { s =>
              val answered = if isBootstrap then s.bootstrapAnswered + node.id else s.bootstrapAnswered
              s.copy(bootstrapAnswered = answered).report(Vector(node))
            }
            _ <- if ours.nonEmpty then checks.supervise(check(node)).void else publishTable
          yield true
      }

    private def withRecord(contact: Contact, fetched: Option[CheckedNode]): Contact =
      fetched.map(_.contact).filter(_.isNewerThan(contact)).fold(contact) { newer =>
        contact.copy(address = contact.address.copy(tcpPort = newer.address.tcpPort), record = newer.record)
      }

    /** A node of our chain that has answered gets a place, and is checked at once, so that it can be given to others.
      */
    private def addOurs(node: Contact, source: NodeTable.Source): IO[Unit] =
      now.flatMap(time =>
        state.update(s => s.copy(table = s.table.addOurs(node, source, time, random)._1).withOurs(node))
      )

    /** False if the table refused the node for its address. */
    private def add(contact: Contact, source: NodeTable.Source): IO[Boolean] =
      now
        .flatMap(time => state.modify(s => s.table.add(contact, source, time, random).leftMap(t => s.copy(table = t))))
        .flatMap {
          case NodeTable.Added.Refused(reason) =>
            IO(stats.recordRejection(reason)).as(reason == RejectReason.Limit)
          case _ => IO.pure(true)
        }

    // ---- Checks -------------------------------------------------------------

    /** PING a node that the table gave out, and tell the table what came of it, whatever that is. */
    private def check(contact: Contact): IO[Unit] =
      def report(answered: Boolean): IO[Unit] = updateTable(_.checked(contact, answered, _, random))
      val ping =
        // The operator blocked it after it got into the table.
        if isBlocked(contact) then report(answered = false)
        else
          network.ping(contact).flatMap {
            case CallResult.NotSent  => updateTable(_.notChecked(contact, _, random))
            case CallResult.NoAnswer => report(answered = false) >> state.update(_.withOursAnswer(contact.id, false))
            case CallResult.Answered(pong) =>
              report(answered = true) >> IO(onLive(contact))
                .whenA(contact.isAtItsRecordsAddress) >> answeredPing(contact, pong)
          }
      ping.handleErrorWith(ex => logFailure(ex) >> updateTable(_.notChecked(contact, _, random))) >> publishTable

    private def answeredPing(contact: Contact, pong: DiscoveryNetwork.PingResult): IO[Unit] =
      val isNewer = contact.record.forall(r => java.lang.Long.compareUnsigned(pong.enrSeq, r.content.seq) > 0)
      for
        fetched <- if isNewer then network.requestEnr(contact).map(_.toOption.flatten) else IO.none
        node = withRecord(contact, fetched)
        _ <- add(node, NodeTable.Source.Configured).whenA(node != contact)
        ours <- ofOurChain(Vector(node))
        _ <- ours.traverse_(addOurs(_, NodeTable.Source.Configured))
      yield ()

    private def updateTable(change: (NodeTable, Long) => NodeTable): IO[Unit] =
      now.flatMap(time => state.update(s => s.copy(table = change(s.table, time))))

    // ---- Lookups ------------------------------------------------------------

    /** The nodes this lookup started from, as in go-ethereum, and all it turned up. */
    private def lookUp(target: NodeId): IO[Vector[Contact]] =
      for
        seeds <- nextSeeds
        begin <- state.get.map(_.table.closest(target, Lookup.ResultSize).filterNot(isBlocked))
        lookup = Lookup(localNodeId, target, begin, seeds)
        found <- Supervisor[IO](await = false).use { queries =>
          Queue.unbounded[IO, (Lookup.Query, CallResult[DiscoveryNetwork.FoundNodes])].flatMap { results =>
            run(lookup, queries, results, Vector.empty)
          }
        }
        // Those of our chain are few: see whether they are there, to start later lookups with them.
        ours <- ofOurChain(found)
        _ <- offer(ours, NodeTable.Source.Configured)
        _ <- IO {
          stats.recordLookup()
          stats.recordFound(found.size)
        }
        _ <- publishTable
      yield seeds ++ begin ++ found

    private def run(
        lookup: Lookup,
        queries: Supervisor[IO],
        results: Queue[IO, (Lookup.Query, CallResult[DiscoveryNetwork.FoundNodes])],
        found: Vector[Contact]
    ): IO[Vector[Contact]] =
      val (started, toSend) = lookup.next
      def send(query: Lookup.Query): IO[Unit] =
        queries.supervise {
          network
            .findNode(query.contact, query.distances)
            .recoverWith { case NonFatal(ex) => logFailure(ex).as(CallResult.NotSent) }
            .flatMap(result => results.offer((query, result)))
        }.void
      toSend.traverse_(send) >> {
        if started.inFlight.isEmpty then IO.pure(found)
        else
          results.take.flatMap { case (query, result) =>
            received(started, query, result).flatMap { case (next, more) => run(next, queries, results, found ++ more) }
          }
      }

    private def received(
        lookup: Lookup,
        query: Lookup.Query,
        result: CallResult[DiscoveryNetwork.FoundNodes]
    ): IO[(Lookup, Vector[Contact])] =
      val asked = query.contact
      def report(useful: Boolean, answered: Boolean): IO[Unit] =
        updateTable(_.findNodeAnswered(asked, useful, _, random)) >> state.update(_.withOursAnswer(asked.id, answered))
      result match
        case CallResult.NotSent  => IO.pure((lookup.failed(asked.id), Vector.empty))
        case CallResult.NoAnswer => report(useful = false, answered = false).as((lookup.failed(asked.id), Vector.empty))
        case CallResult.Answered(answer) =>
          val contacts = answer.nodes.map(_.contact).filterNot(isBlocked)
          val (next, found) = lookup.answered(asked.id, contacts)
          report(useful = answer.nodes.nonEmpty, answered = true) >>
            found.traverse_(add(_, NodeTable.Source.Relayed(asked.address.ip))).as((next, found.toVector))

    /** A few nodes of our own chain to start a lookup with, others each time. Forgets those that are not of our chain
      * any more, as after a fork.
      */
    private def nextSeeds: IO[Vector[Contact]] =
      for
        known <- state.get.map(s => (s.ours.map(_.contact) ++ s.table.ours).distinctBy(_.id))
        still <- ofOurChain(known).map(_.map(_.id).toSet)
        gone = known.map(_.id).toSet -- still
        seeds <- state.modify { s =>
          val (first, rest) = s.ours.filterNot(o => gone(o.contact.id)).splitAt(Lookup.MaxSeeds)
          (s.copy(ours = rest ++ first, table = s.table.withoutOurs(gone)), first.map(_.contact).filterNot(isBlocked))
        }
      yield seeds

    private def publishTable: IO[Unit] =
      for
        s <- state.get
        contacts = s.table.entries.map(_.contact)
        ours <- ofOurChain(contacts)
        _ <- IO {
          stats.publish(
            DiscoveryStats.Table(
              bootnodes = start.bootstrap.count(_.id != localNodeId),
              bootnodesAnswered = s.bootstrapAnswered.size,
              nodes = contacts.size,
              live = s.table.liveCount,
              withEth = ours.size,
              withoutTcp = contacts.count(_.address.tcpPort.isEmpty)
            )
          )
        }
      yield ()
