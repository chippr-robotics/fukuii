package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{InetAddress, InetSocketAddress}

import scala.collection.immutable.VectorMap
import scala.concurrent.duration.*
import scala.util.Random
import scala.util.control.NonFatal

import cats.~>
import cats.effect.{Deferred, IO, Ref, Resource, SyncIO}
import cats.effect.std.{Queue, Supervisor}
import cats.effect.std.unsafe.BoundedQueue
import cats.effect.syntax.all.concurrentParTraverseOps
import cats.syntax.all.*
import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.ethereum.{AddressLimits, DiscoveryStats, EthereumNodeRecord, RejectReason}
import com.typesafe.scalalogging.LazyLogging
import scodec.bits.ByteVector

/** Finds nodes over discv5: enrols with the starting points, keeps the [[NodeTable]] checked, and looks up nodes when
  * asked to. The checked nodes are also what we give to others.
  */
trait DiscoveryService:

  /** Look up a random target. Returns the nodes this turned up, those it started from, and those that came to us in
    * other ways since the last time. So a node we know is returned again and again, or it could not be dialled again.
    * Their records are checked. Waits for enrolment to finish; enrols again if no node is left to ask. Nodes that the
    * limits of the [[NodeTable]] refuse are left out.
    */
  def lookup: IO[Vector[DiscoveryService.Found]]

  /** The nodes we know that have answered us at the address given: those of our chain with any answer, the others with
    * a PONG.
    */
  def nodes: IO[Vector[Contact]]

  /** Nodes found elsewhere, which may or may not speak discv5. They are asked one after the other, at a fixed rate, and
    * those that answer are used. Does not wait; if too many are waiting already, the rest is left out.
    */
  def offer(nodes: Vector[Contact], source: NodeTable.Source): IO[Unit]

  /** A node shook hands with us from this address. For the network thread: never blocks. False if there are too many.
    */
  def arrived(node: Contact, observed: InetSocketAddress): Boolean

  /** Whether we know this node because it contacted us before we asked it anything. For any thread: never blocks. */
  def isCaller(node: NodeId): Boolean

  /** We connected to this node, and it is a peer: it is of our chain. A few of these always have a place among the
    * nodes that lookups start from.
    */
  def connected(node: NodeId): IO[Unit]

  /** Records of nodes at these log-distances from us that have answered a PING, for an answer to `asker`
    * ([[NodeTable.recordsFor]]). For the network thread: never blocks.
    */
  def recordsFor(distances: List[Int], limit: Int, asker: InetAddress): List[EthereumNodeRecord]

object DiscoveryService extends LazyLogging:

  /** A node that a lookup returned.
    *
    * @param hasAnswered
    *   whether it has answered us at this address. Only then may it be dialled. We only heard of the others: they show
    *   that the search gets on. Those of our chain are asked soon, and returned again if they answer.
    */
  final case class Found(contact: Contact, hasAnswered: Boolean)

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
    * @param onPong
    *   told of each answer to a PING of ours: the address that answered, where it sees us, and whether we asked that
    *   node first, not it us
    * @param hasCalled
    *   whether the node with this key contacted us before we asked it anything, over another protocol
    */
  final case class Environment(
      ofOurChain: Vector[Contact] => IO[Vector[Contact]] = _ => IO.pure(Vector.empty),
      isBlocked: InetAddress => Boolean = _ => false,
      onPong: (InetAddress, InetSocketAddress, Boolean) => Unit = (_, _, _) => (),
      hasCalled: PublicKey => Boolean = _ => false
  )

  /** How often to enrol again and look ourselves up, as in go-ethereum. */
  val RefreshInterval: FiniteDuration = 30.minutes

  /** After this time the next lookup starts from a bootstrap node again, if the last one answered. */
  val BootstrapInterval: FiniteDuration = 15.seconds

  /** The first pause after none of the bootstrap nodes has answered. It doubles up to [[MaxBootstrapPause]]. */
  val BootstrapPause: FiniteDuration = 1.minute
  val MaxBootstrapPause: FiniteDuration = 8.minutes

  /** How often to ask a node that was found elsewhere. */
  val OfferInterval: FiniteDuration = 500.millis

  /** How long not to ask such a node again. */
  val OfferMemory: FiniteDuration = 1.hour

  /** How we came to know a node of our own chain. Each origin has its own places among the nodes that lookups start
    * from ([[State.takeSeeds]]).
    */
  enum Origin(val places: Int):
    /** A peer we connected to, or a bootstrap node. */
    case Kept extends Origin(16)

    /** From outside discv5: a public list, discv4 or the last run. */
    case Given extends Origin(24)

    /** Named by another node, or it contacted us. */
    case Found extends Origin(24)

  /** The most nodes of our own chain to remember as starting points of lookups, bootstrap nodes not counted. */
  val MaxOurs: Int = Origin.values.map(_.places).sum

  /** The most of them at one address and in one network, bootstrap nodes not counted. */
  val OursLimits: AddressLimits = AddressLimits(perAddress = 1, perNetwork = 1, perProvider = 1)

  /** The most nodes of our own chain that answered but found no place among those, one of a network, and how long they
    * wait. That is longer than [[OfferMemory]], so that one found by discv4 is asked again in this time.
    */
  val MaxWaiting: Int = 64
  val WaitingTime: FiniteDuration = 2.hours

  /** How many of the nodes that a lookup starts from are peers we connected to, if there are any. */
  val SeedsFromPeers: Int = Lookup.MaxSeeds / 2

  /** How long a node of our own chain must have answered to count as proven ([[NodeTable.addOurs]]). */
  val ProvenAfter: FiniteDuration = 30.minutes

  /** Requests in a row without an answer after which one of them is forgotten. */
  val MaxOursFailures: Int = 3

  /** How long to let a node be that has just shaken hands with us, before we send it a request of our own. */
  val ArrivalPause: FiniteDuration = 1.second

  private[v5] val MaxOffers: Int = 256
  private[v5] val MaxOffersRemembered: Int = 4096
  private[v5] val MaxArrivals: Int = 256
  private[v5] val MaxUnreported: Int = 1024
  private[v5] val MaxConnected: Int = 64
  private[v5] val MaxCallers: Int = 1024
  private val EnrolParallelism = 16

  /** The longest sleep between two looks at what has to be checked: a new node may be due before that. */
  private val MaxCheckPause = 1.second

  /** @param searches
    *   whether to look for nodes. If not, the service only checks the nodes that shake hands with us, so that it can
    *   give them to others. It asks nobody else, and [[DiscoveryService.lookup]] is not to be called.
    */
  def apply(
      localNodeId: NodeId,
      network: DiscoveryNetwork,
      start: StartingPoints,
      environment: Environment = Environment(),
      stats: DiscoveryStats = new DiscoveryStats,
      random: Random = new Random(new java.security.SecureRandom),
      searches: Boolean = true
  ): Resource[IO, DiscoveryService] =
    for
      _ <- Resource.eval(IO(stats.publish(DiscoveryStats.Table.Empty)))
      // A reference that the network thread can read as well.
      shared <- Resource.eval(IO(Ref.unsafe[SyncIO, State](State(NodeTable.empty(localNodeId)))))
      enrolled <- Resource.eval(Deferred[IO, Unit])
      arrivals <- Resource.eval(Queue.unsafeBounded[IO, (Contact, InetSocketAddress)](MaxArrivals))
      // Cancels the checks under way when the service is released.
      checks <- Supervisor[IO](await = false)
      service = new Impl(localNodeId, network, start, environment, stats, random, shared, enrolled, arrivals, checks)
      search = if searches then List(service.enrolAndRefresh, service.takeOffers) else Nil
      _ <- Resource.eval(enrolled.complete(()).whenA(!searches))
      _ <- (search ++ List(service.keepChecking, service.takeArrivals)).traverse_(_.background)
    yield service

  /** A node of our own chain that has answered us.
    *
    * @param since
    *   when it first did
    * @param isBootstrap
    *   it is a bootstrap node, for which there are no limits
    * @param failures
    *   requests in a row without an answer
    */
  final private[v5] case class Ours(
      contact: Contact,
      origin: Origin,
      since: Long,
      isBootstrap: Boolean = false,
      failures: Int = 0
  ):
    def isProven(now: Long): Boolean = now - since >= ProvenAfter.toNanos

  /** Whose turn it is among the bootstrap nodes to be one of the nodes that a lookup starts from.
    *
    * @param next
    *   the place in the list
    * @param silent
    *   how many in a row did not answer
    * @param dueAt
    *   when the next one can have its turn; at once if there is no time
    * @param asked
    *   the one that had its turn last
    */
  final private[v5] case class BootstrapTurn(
      next: Int = 0,
      silent: Int = 0,
      dueAt: Option[Long] = None,
      asked: Option[NodeId] = None
  ):
    /** The next one, if it is time. If it does not answer, the one after it has its turn at once. After a round without
      * an answer there is a pause.
      */
    def take(bootstrap: Vector[Contact], now: Long): (BootstrapTurn, Option[Contact]) =
      if bootstrap.isEmpty || dueAt.exists(_ - now > 0) then (this, None)
      else
        val node = bootstrap(next % bootstrap.size)
        val count = silent + 1
        val pause = Option.when(count % bootstrap.size == 0) {
          val doublings = (count / bootstrap.size - 1).min(8)
          (BootstrapPause * (1L << doublings)).min(MaxBootstrapPause)
        }
        (BootstrapTurn((next + 1) % bootstrap.size, count, pause.map(now + _.toNanos), Some(node.id)), Some(node))

    def answered(node: NodeId, now: Long): BootstrapTurn =
      if asked.contains(node) then copy(silent = 0, dueAt = Some(now + BootstrapInterval.toNanos)) else this

  /** @param origin
    *   where it counts if it is of our chain
    */
  final private[v5] case class Offer(contact: Contact, source: NodeTable.Source, origin: Origin = Origin.Given)

  /** @param ours
    *   nodes of our own chain, whether or not the table has room for them. The next lookup starts with the first ones
    *   of each origin.
    * @param waiting
    *   nodes of our own chain that found no place among those. No lookup starts with them, but they can prove that they
    *   answer for long.
    * @param preferred
    *   offers of nodes of our own chain, which go first
    * @param others
    *   the other offers
    * @param offered
    *   when a node was last asked because of an offer
    * @param unreported
    *   nodes to return with the next lookup
    * @param connected
    *   nodes we connected to last, as it may take a while until they answer over discv5
    * @param callers
    *   the last nodes that contacted us before we asked them anything, whether or not the table has room for them. The
    *   table remembers it too, for as long as it has the node.
    */
  final private[v5] case class State(
      table: NodeTable,
      ours: Vector[Ours] = Vector.empty,
      waiting: Vector[Ours] = Vector.empty,
      preferred: Vector[Offer] = Vector.empty,
      others: Vector[Offer] = Vector.empty,
      offered: Map[NodeId, Long] = Map.empty,
      unreported: Vector[Contact] = Vector.empty,
      bootstrapAnswered: Set[NodeId] = Set.empty,
      bootstrapTurn: BootstrapTurn = BootstrapTurn(),
      connected: Vector[NodeId] = Vector.empty,
      callers: Vector[NodeId] = Vector.empty
  ):
    /** One of our chain that answered. A new one does not push out another. */
    def withOurs(contact: Contact, origin: Origin, now: Long, isBootstrap: Boolean = false): State =
      val from = if isBootstrap || connected.contains(contact.id) then Origin.Kept else origin
      ours.find(_.contact.id == contact.id) match
        case Some(known) if !isBootstrap && known.contact.address.ip != contact.address.ip =>
          // It counts at its new address from now on, if there is room.
          copy(ours = ours.filterNot(_.contact.id == contact.id)).withOurs(contact, known.origin, now)
        case Some(known) =>
          val to = if from == Origin.Kept && placesLeft(from) > 0 then from else known.origin
          replace(known.copy(contact = contact, origin = to, failures = 0))
        case None if isBootstrap => copy(ours = ours :+ Ours(contact, from, now, isBootstrap = true))
        case None =>
          val counted = ours.filterNot(_.isBootstrap).foldLeft(OursLimits.empty)((t, o) => t.add(o.contact.address.ip))
          // A peer that finds no place among the kept ones can have one of the others.
          val place = List(from, origin).find(placesLeft(_) > 0)
          val before = stillWaiting(now)
            .find(o => o.contact.id == contact.id && o.contact.address.ip == contact.address.ip)
          val since = before.fold(now)(_.since)
          place
            .filter(_ => counted.hasRoom(contact.address.ip))
            .fold(withWaiting(Ours(contact, from, since), now)) { to =>
              copy(
                ours = ours :+ Ours(contact, to, since),
                waiting = waiting.filterNot(_.contact.id == contact.id)
              )
            }

    private def withWaiting(node: Ours, now: Long): State =
      val others = stillWaiting(now).filterNot(_.contact.id == node.contact.id)
      val counted = others.foldLeft(OursLimits.empty)((t, o) => t.add(o.contact.address.ip))
      val hasRoom = others.size < MaxWaiting && counted.hasRoom(node.contact.address.ip)
      copy(waiting = if hasRoom then others :+ node else others)

    private def stillWaiting(now: Long): Vector[Ours] = waiting.filter(now - _.since < WaitingTime.toNanos)

    /** This node, if it is of our chain and has answered for long. */
    def proven(id: NodeId, now: Long): Option[Contact] =
      (ours ++ waiting).find(o => o.contact.id == id && o.isProven(now)).map(_.contact)

    private def placesLeft(origin: Origin): Int =
      origin.places - ours.count(o => o.origin == origin && !o.isBootstrap)

    private def replace(changed: Ours): State =
      copy(ours = ours.map(o => if o.contact.id == changed.contact.id then changed else o))

    /** We connected to this node. */
    def withConnected(id: NodeId, now: Long): State =
      val remembered = copy(connected = (connected.filterNot(_ == id) :+ id).takeRight(MaxConnected))
      val known = answered.find(_.id == id)
      known.fold(remembered)(remembered.withOurs(_, Origin.Found, now))

    /** This node contacted us before we asked it anything. */
    def withCaller(id: NodeId): State =
      copy(table = table.markCaller(id), callers = (callers.filterNot(_ == id) :+ id).takeRight(MaxCallers))

    def isCaller(id: NodeId): Boolean = table.isCaller(id) || callers.contains(id)

    /** Whether the node is in the table or among ours. */
    def knows(id: NodeId): Boolean = table.contains(id) || ours.exists(_.contact.id == id)

    /** The nodes that have answered us at the address we have for them. For a node that is not of our chain only a PONG
      * counts.
      */
    def answered: Vector[Contact] = (ours.map(_.contact) ++ table.live).distinctBy(_.id)

    /** Whether this node has answered us at this address. */
    def hasAnswered(contact: Contact): Boolean =
      table.isLive(contact) || ours.exists(o => o.contact.id == contact.id && o.contact.hasSameEndpoint(contact))

    /** The nodes to start a lookup with, all of our chain: [[SeedsFromPeers]] peers, if there are any; then the next
      * one of each origin and one from the table, in any order; then more of the first until there are enough. They go
      * to the end of the queue.
      */
    def takeSeeds(isUsable: Contact => Boolean, random: Random): (State, Vector[Contact]) =
      val usable = ours.filter(o => isUsable(o.contact))
      val peers = usable.map(_.contact).filter(c => connected.contains(c.id)).take(SeedsFromPeers)
      val firsts = Origin.values.toVector.flatMap(origin => usable.find(_.origin == origin)).map(_.contact)
      // Each network with the same chance, however many nodes it has there, and whether or not they are among ours.
      val inTable = random
        .shuffle(table.ours.filter(isUsable))
        .distinctBy(c => SourceNetwork.slash24(c.address.ip))
      val fromTable = inTable.lift(random.nextInt(inTable.size.max(1)))
      val seeds =
        (peers ++ random.shuffle(firsts ++ fromTable) ++ usable.map(_.contact)).distinctBy(_.id).take(Lookup.MaxSeeds)
      val chosen = seeds.map(_.id).toSet
      val (used, rest) = ours.partition(o => chosen(o.contact.id))
      (copy(ours = rest ++ used), seeds)

    /** What came of a request to a node, if it is one of ours. */
    def withOursAnswer(id: NodeId, answered: Boolean): State =
      def counted(nodes: Vector[Ours]) = nodes.flatMap { o =>
        if o.contact.id != id then Some(o)
        else if answered then Some(o.copy(failures = 0))
        else Option.when(o.failures + 1 < MaxOursFailures)(o.copy(failures = o.failures + 1))
      }
      copy(ours = counted(ours), waiting = counted(waiting))

    /** These are not of our chain any more. */
    def withoutOurs(gone: Set[NodeId]): State =
      def still(nodes: Vector[Ours]) = nodes.filterNot(o => gone(o.contact.id))
      copy(ours = still(ours), waiting = still(waiting), table = table.withoutOurs(gone))

    def report(contacts: Vector[Contact]): State =
      copy(unreported = (unreported ++ contacts).takeRight(MaxUnreported))

    /** All of these offers have the same origin. */
    def withOffers(preferredOffers: Vector[Offer], otherOffers: Vector[Offer], now: Long): State =
      val queuedNow = (preferred ++ others).map(_.contact.id).toSet
      def fresh(offers: Vector[Offer]) = offers.distinctBy(_.contact.id).filter { o =>
        val id = o.contact.id
        !queuedNow(id) && !offered.get(id).exists(now - _ < OfferMemory.toNanos)
      }
      // Those of a public list are what it says they are; the others are few of one network, for each origin.
      def queued(before: Vector[Offer], more: Vector[Offer]): Vector[Offer] =
        def isCounted(offer: Offer) = offer.source != NodeTable.Source.Published
        val counted = before
          .filter(o => isCounted(o) && more.headOption.exists(_.origin == o.origin))
          .foldLeft(AddressLimits.Dialling.empty)((t, o) => t.add(o.contact.address.ip))
        more
          .foldLeft((counted, before)) { case ((tally, queue), offer) =>
            val ip = offer.contact.address.ip
            if !isCounted(offer) then (tally, queue :+ offer)
            else if tally.hasRoom(ip) then (tally.add(ip), queue :+ offer)
            else (tally, queue)
          }
          ._2
          .take(MaxOffers)
      copy(preferred = queued(preferred, fresh(preferredOffers)), others = queued(others, fresh(otherOffers)))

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
      shared: Ref[SyncIO, State],
      enrolled: Deferred[IO, Unit],
      arrivals: BoundedQueue[IO, (Contact, InetSocketAddress)],
      checks: Supervisor[IO]
  ) extends DiscoveryService:
    import environment.*
    import NodeTable.Added

    private val now: IO[Long] = IO.monotonic.map(_.toNanos)

    private val state: Ref[IO, State] = shared.mapK(
      new (SyncIO ~> IO):
        def apply[A](fa: SyncIO[A]): IO[A] = fa.to[IO]
    )

    override def recordsFor(distances: List[Int], limit: Int, asker: InetAddress): List[EthereumNodeRecord] =
      shared.get.unsafeRunSync().table.recordsFor(distances, limit, asker, random)

    override def isCaller(node: NodeId): Boolean = shared.get.unsafeRunSync().isCaller(node)

    override def lookup: IO[Vector[Found]] =
      for
        _ <- enrolled.get
        _ <- state.get.map(s => s.table.size == 0 && s.ours.isEmpty).ifM(enrol, IO.unit)
        target <- IO(NodeId(ByteVector.view(random.nextBytes(NodeId.Size))))
        found <- lookUp(target)
        others <- state.modify(s => (s.copy(unreported = Vector.empty), s.unreported))
      yield newestOfEach(others.map(Found(_, hasAnswered = true)) ++ found).filterNot(f => isBlocked(f.contact))

    override def nodes: IO[Vector[Contact]] =
      state.get.map(_.answered)

    override def offer(nodes: Vector[Contact], source: NodeTable.Source): IO[Unit] =
      offer(nodes, source, Origin.Given)

    private def offer(nodes: Vector[Contact], source: NodeTable.Source, origin: Origin): IO[Unit] =
      for
        time <- now
        before <- state.get
        usable = nodes.filterNot(c => c.id == localNodeId || isBlocked(c) || before.ours.exists(_.contact.id == c.id))
        // A node from a list for our chain, or one of our chain by its record.
        ours <- if source == NodeTable.Source.Published then IO.pure(usable) else whichAreOurs(usable)
        oursIds = ours.map(_.id).toSet
        (preferred, others) = usable.map(Offer(_, source, origin)).partition(o => oursIds(o.contact.id))
        // The table has its own checks; nodes of our chain are too few to wait for them.
        _ <- state.update(_.withOffers(preferred, others.filterNot(o => before.table.contains(o.contact.id)), time))
      yield ()

    override def arrived(node: Contact, observed: InetSocketAddress): Boolean =
      // At once, as the other protocol may ask it before the arrival has its turn. We would ask a bootstrap node anyway.
      if !isBootstrap(node.id) then
        shared.update(s => if s.knows(node.id) then s else s.withCaller(node.id)).unsafeRunSync()
      arrivals.unsafeTryOffer((node, observed))

    override def connected(node: NodeId): IO[Unit] = now.flatMap(time => state.update(_.withConnected(node, time)))

    /** `ofOurChain`, but none if it fails: what a node says of its chain, or our own disk, must not stop a search. */
    private def whichAreOurs(nodes: Vector[Contact]): IO[Vector[Contact]] =
      checkChain(nodes).map(_.getOrElse(Vector.empty))

    /** None if it fails. */
    private def checkChain(nodes: Vector[Contact]): IO[Option[Vector[Contact]]] =
      if nodes.isEmpty then IO.pure(Some(Vector.empty))
      else
        IO.defer(ofOurChain(nodes))
          .map(Option(_))
          .handleErrorWith(ex => IO(logger.error("Cannot tell which nodes are of our chain", ex)).as(None))

    /** Each node once, with its newest record. */
    private def newestOfEach(found: Vector[Found]): Vector[Found] =
      found
        .foldLeft(VectorMap.empty[NodeId, Found]) { (all, f) =>
          if all.get(f.contact.id).exists(known => !f.contact.isNewerThan(known.contact)) then all
          else all.updated(f.contact.id, f)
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
        offer(start.known, NodeTable.Source.Configured)
          .whenA(s.bootstrapAnswered.nonEmpty)
          .handleErrorWith(ex => IO(logger.error("discv5 cannot use the nodes of the last run", ex)))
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
        _ <- next.traverse_(offer =>
          checks.supervise(ask(offer.contact, offer.source, offer.origin).handleErrorWith(logFailure))
        )
      yield ()
    }

    /** Those that come before enrolment is done wait for it. */
    def takeArrivals: IO[Unit] = enrolled.get >> forever("arrival") {
      for
        first <- arrivals.take
        others <- arrivals.tryTakeN(None)
        // They may still be waiting for our answers.
        _ <- IO.sleep(ArrivalPause)
        _ <- (first :: others).traverse_ { case (node, observed) => arrive(node, observed).unlessA(isBlocked(node)) }
      yield ()
    }

    private def arrive(node: Contact, observed: InetSocketAddress): IO[Unit] =
      val source = NodeTable.Source.Inbound(observed)
      for
        known <- state.get.map(_.hasAnswered(node))
        added <- add(node, source)
        // It answered our challenge at that address, so it is there, whether or not the table has room for it.
        isThere = added != Added.Refused(RejectReason.Address)
        ours <- if isThere then whichAreOurs(Vector(node)) else IO.pure(Vector.empty)
        _ <- ours.traverse_(addOurs(_, source, Origin.Found))
        _ <- reportIfAccepted(node, added).whenA(isThere && !known)
      yield ()

    private def logFailure(ex: Throwable): IO[Unit] = IO(logger.error("discv5 request failed", ex))

    // ---- Enrolment ----------------------------------------------------------

    private def enrol: IO[Unit] =
      /** Whether one of them answered. */
      def askAll(nodes: Vector[Contact]): IO[Boolean] =
        nodes
          .filterNot(c => c.id == localNodeId || isBlocked(c))
          .parTraverseN(EnrolParallelism)(c => ask(c, NodeTable.Source.Configured, Origin.Given))
          .map(_.exists(identity))
      for
        answered <- askAll(start.bootstrap)
        _ <- askAll(start.known).unlessA(answered)
        found <- lookUp(localNodeId, mayStartFromBootstrap = answered)
        _ <- state.update(_.report(found.filter(_.hasAnswered).map(_.contact)))
      yield ()

    /** Ask a node for its record, and use it if it answers. It stays at the address where it answered, whatever the
      * record says.
      */
    private def ask(contact: Contact, source: NodeTable.Source, origin: Origin): IO[Boolean] =
      network.requestEnr(contact).flatMap {
        case CallResult.NoAnswer | CallResult.NotSent => IO.pure(false)
        case CallResult.Answered(fetched) =>
          val node = withRecord(contact, fetched)
          for
            added <- add(node, source)
            ours <- whichAreOurs(Vector(node))
            _ <- ours.traverse_(addOurs(_, source, origin))
            _ <- state
              .update(s => s.copy(bootstrapAnswered = s.bootstrapAnswered + node.id))
              .whenA(isBootstrap(node.id))
            _ <- reportIfAccepted(node, added)
            _ <- if ours.nonEmpty then checks.supervise(check(node)).void else publishTable
          yield true
      }

    private def isBootstrap(id: NodeId): Boolean = start.bootstrap.exists(_.id == id)

    /** Return this node with the next lookup, unless the table refused it and it has no place among ours either. */
    private def reportIfAccepted(node: Contact, added: Added): IO[Unit] =
      state.update(s => if !isRefused(added) || s.knows(node.id) then s.report(Vector(node)) else s)

    private def isRefused(added: Added): Boolean = added match
      case Added.Refused(_) => true
      case _                => false

    private def withRecord(contact: Contact, fetched: Option[CheckedNode]): Contact =
      fetched.map(_.contact).filter(_.isNewerThan(contact)).fold(contact) { newer =>
        contact.copy(address = contact.address.copy(tcpPort = newer.address.tcpPort), record = newer.record)
      }

    /** A node of our chain that has answered gets a place, and is checked at once, so that it can be given to others.
      */
    private def addOurs(node: Contact, source: NodeTable.Source, origin: Origin): IO[Unit] =
      now.flatMap { time =>
        state.update { s =>
          val known = s.withOurs(node, origin, time, isBootstrap(node.id))
          val isProven = known.proven(node.id, time).isDefined
          known.copy(table = known.table.addOurs(node, source, time, random, isProven)._1)
        }
      }

    private def add(contact: Contact, source: NodeTable.Source): IO[Added] =
      now
        .flatMap(time => state.modify(s => s.table.add(contact, source, time, random).leftMap(t => s.copy(table = t))))
        .flatTap {
          case Added.Refused(reason) => IO(stats.recordRejection(reason))
          case _                     => IO.unit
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
              for
                // Remembered here, as the other protocol may forget the node first.
                calledElsewhere <- IO(hasCalled(contact.publicKey))
                _ <- state.update(_.withCaller(contact.id)).whenA(calledElsewhere)
                before <- state.get
                known = before.hasAnswered(contact)
                isChosen = !before.isCaller(contact.id)
                _ <- report(answered = true)
                _ <- pong.observed
                  .traverse_(us => IO(onPong(contact.address.ip, us, isChosen)))
                _ <- answeredPing(contact, pong, isFirst = !known)
              yield ()
          }
      (ping.handleErrorWith(ex => logFailure(ex) >> updateTable(_.notChecked(contact, _, random))) >> publishTable)
        .handleErrorWith(logFailure)

    /** @param isFirst
      *   it had not answered at this address before
      */
    private def answeredPing(contact: Contact, pong: DiscoveryNetwork.PingResult, isFirst: Boolean): IO[Unit] =
      val isNewer = contact.record.forall(r => java.lang.Long.compareUnsigned(pong.enrSeq, r.content.seq) > 0)
      for
        fetched <- if isNewer then network.requestEnr(contact).map(_.toOption.flatten) else IO.none
        node = withRecord(contact, fetched)
        _ <- add(node, NodeTable.Source.Configured).whenA(node != contact)
        ours <- whichAreOurs(Vector(node))
        _ <- ours.traverse_(addOurs(_, NodeTable.Source.Configured, Origin.Found))
        _ <- state.update(_.report(ours)).whenA(isFirst)
      yield ()

    private def updateTable(change: (NodeTable, Long) => NodeTable): IO[Unit] =
      now.flatMap(time => state.update(s => s.copy(table = change(s.table, time))))

    // ---- Lookups ------------------------------------------------------------

    /** The nodes this lookup started from, as in go-ethereum, and all it turned up. When it is time, it also starts
      * from a bootstrap node, of whatever chain, and whether or not the table has it.
      *
      * @param mayStartFromBootstrap
      *   not if all of them have just been asked in vain
      */
    private def lookUp(target: NodeId, mayStartFromBootstrap: Boolean = true): IO[Vector[Found]] =
      for
        time <- now
        usable = start.bootstrap.filterNot(c => !mayStartFromBootstrap || c.id == localNodeId || isBlocked(c))
        bootstrap <- state.modify { s =>
          val (turn, node) = s.bootstrapTurn.take(usable, time)
          (s.copy(bootstrapTurn = turn), node)
        }
        seeds <- nextSeeds
        begin <- state.get.map(_.table.closest(target, Lookup.ResultSize).filterNot(isBlocked))
        lookup = Lookup(localNodeId, target, begin, bootstrap.toVector ++ seeds)
        found <- Supervisor[IO](await = false).use { queries =>
          Queue.unbounded[IO, (Lookup.Query, CallResult[DiscoveryNetwork.FoundNodes])].flatMap { results =>
            run(lookup, queries, results, Vector.empty)
          }
        }
        // Those of our chain are few: see whether they are there, to start later lookups with them.
        ours <- whichAreOurs(found.map(_._1))
        _ <- offer(ours, NodeTable.Source.Configured, Origin.Found)
        _ <- IO {
          stats.recordLookup()
          stats.recordFound(found.size)
        }
        _ <- publishTable
        turnedUp = seeds ++ begin ++ found.collect { case (node, true) => node }
        end <- state.get
      yield turnedUp.map(node => Found(node, end.hasAnswered(node)))

    /** All nodes that turned up, each with whether the table took it. */
    private def run(
        lookup: Lookup,
        queries: Supervisor[IO],
        results: Queue[IO, (Lookup.Query, CallResult[DiscoveryNetwork.FoundNodes])],
        found: Vector[(Contact, Boolean)]
    ): IO[Vector[(Contact, Boolean)]] =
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
    ): IO[(Lookup, Vector[(Contact, Boolean)])] =
      val asked = query.contact
      def report(useful: Boolean, answered: Boolean): IO[Unit] =
        updateTable(_.findNodeAnswered(asked, useful, _, random)) >> state.update(_.withOursAnswer(asked.id, answered))
      result match
        case CallResult.NotSent  => IO.pure((lookup.failed(asked.id), Vector.empty))
        case CallResult.NoAnswer => report(useful = false, answered = false).as((lookup.failed(asked.id), Vector.empty))
        case CallResult.Answered(answer) =>
          val contacts = answer.nodes.map(_.contact).filterNot(isBlocked)
          val (next, found) = lookup.answered(asked.id, contacts)
          report(useful = answer.nodes.nonEmpty, answered = true) >> placeForProven(asked.id) >>
            bootstrapIsThere(asked).whenA(isBootstrap(asked.id)) >>
            found.toVector
              .traverse(c => add(c, NodeTable.Source.Relayed(asked.address.ip)).map(added => (c, !isRefused(added))))
              .map((next, _))

    /** This bootstrap node has answered. Ask for its record if we do not have it, or have forgotten the node. */
    private def bootstrapIsThere(node: Contact): IO[Unit] =
      now
        .flatMap(time =>
          state.modify { s =>
            val isMissing = !s.bootstrapAnswered(node.id) || !s.knows(node.id)
            (s.copy(bootstrapTurn = s.bootstrapTurn.answered(node.id, time)), isMissing)
          }
        )
        .ifM(
          checks.supervise(ask(node, NodeTable.Source.Configured, Origin.Given).handleErrorWith(logFailure)).void,
          IO.unit
        )

    /** A node of our chain that still answers after a long time gets a place in the table if it has none. */
    private def placeForProven(id: NodeId): IO[Unit] =
      now.flatMap { time =>
        state.update { s =>
          s.proven(id, time).filterNot(_ => s.table.contains(id)).fold(s) { node =>
            s.copy(table = s.table.addOurs(node, NodeTable.Source.Configured, time, random, proven = true)._1)
          }
        }
      }

    /** A few nodes of our own chain to start a lookup with, others each time. Forgets those that are not of our chain
      * any more, as after a fork.
      */
    private def nextSeeds: IO[Vector[Contact]] =
      for
        known <- state.get.map(s => ((s.ours ++ s.waiting).map(_.contact) ++ s.table.ours).distinctBy(_.id))
        still <- checkChain(known)
        gone = still.fold(Set.empty[NodeId])(nodes => known.map(_.id).toSet -- nodes.map(_.id))
        seeds <- state.modify { s =>
          s.withoutOurs(gone).takeSeeds(!isBlocked(_), random)
        }
      yield seeds

    private def publishTable: IO[Unit] =
      for
        s <- state.get
        contacts = s.table.entries.map(_.contact)
        ours <- whichAreOurs(contacts)
        _ <- IO {
          stats.publish(
            DiscoveryStats.Table(
              bootnodes = start.bootstrap.count(_.id != localNodeId),
              bootnodesAnswered = s.bootstrapAnswered.size,
              nodes = contacts.size,
              live = s.table.liveCount,
              withEth = ours.size,
              withoutTcp = contacts.count(_.address.tcpPort.isEmpty),
              remembered = DiscoveryStats.RememberedByV5
                .zip(
                  List(
                    s.table.sizeWithReplacements,
                    s.ours.size,
                    s.waiting.size,
                    s.preferred.size + s.others.size,
                    s.offered.size,
                    s.unreported.size,
                    s.connected.size,
                    s.callers.size
                  )
                )
                .toMap
            )
          )
        }
      yield ()
