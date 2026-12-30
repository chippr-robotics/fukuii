package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.InetAddress
import java.util.Base64

import scala.collection.mutable
import scala.concurrent.duration.*
import scala.util.Random

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import com.chipprbots.scalanet.discovery.ethereum.{AddressLimits, LookupPause}
import com.chipprbots.scalanet.discovery.ethereum.LookupPause.Yield

import ContactFixture.*
import DiscoveryService.{Environment, StartingPoints}
import FakeDiscoveryNetwork.Reaction

/** How the search for the few nodes of our own chain goes in a network that all chains share (spec 041, T023), on
  * virtual time.
  *
  * The numbers decide question Q2 of the plan: whether a part of each bucket must be reserved for nodes of our own
  * chain, which the nodes of go-ethereum do not do. The rule, set before the first run: the reserve is needed if
  * without it
  *
  *   - finding 10 of 19 nodes takes more than 150 s in the median, half of what SC-001 allows, or more than 300 s ever;
  *   - finding both others of a chain of 3 takes more than 300 s ever.
  *
  * The second is the case, so [[NodeTable.addOurs]] exists. The runs that compare are not part of the test suite: `sbt
  * "scalanetDiscovery/Test/runMain com.chipprbots.scalanet.discovery.ethereum.v5.DiscoverySimulation"`.
  *
  * The model: every node knows up to 16 live nodes at each distance, at most two of one network, chosen at random as in
  * a network that has run for long, and gives up to 16 of them per request, the first distance first. Nodes of our
  * chain that run fukuii have a real [[NodeTable]]. One node in ten is gone, and nobody knows it. An answer takes 20 to
  * 200 ms. The service is the real one; it looks up nodes as the dialler makes it do while it wants peers: a second
  * apart, and with longer pauses while a lookup brings nobody new to dial ([[LookupPause]]).
  *
  * There can be a crowd too: many nodes of our chain in a few networks, half of them IPv4 /24s, each in another /16,
  * and half IPv6 /32s. They contact us. Half of them know only each other, the others only nodes that do not answer, at
  * the addresses of the other nodes of our chain and beside them.
  */
object DiscoverySimulation:

  private val OurChain = 1

  /** What the nodes that run fukuii have in their tables. */
  enum Tables:
    /** No nodes of our chain but by chance. */
    case WithoutReserve

    /** All nodes started lately. */
    case New

    /** All nodes have answered for long. */
    case Old

    /** Those of our chain are new among nodes that have answered for long. */
    case NewAmongOld

  /** @param others
    *   nodes of our chain beside us
    * @param withFukuii
    *   those of them that run fukuii; the bootstrap node is the first of them
    * @param crowdNetworks
    *   the networks of the crowd, with [[CrowdPerNetwork]] nodes each
    * @param crowdFirst
    *   whether everybody else is silent for the first [[HeadStart]], and the nodes that run fukuii met the crowd first
    * @param bootstrapIsThere
    *   whether the bootstrap node answers from the start all the same
    */
  final case class Shape(
      nodes: Int,
      others: Int,
      withFukuii: Int,
      bootstrapIsOurs: Boolean,
      crowdNetworks: Int = 0,
      crowdFirst: Boolean = false,
      bootstrapIsThere: Boolean = false
  )

  val ChainOf20: Shape = Shape(nodes = 900, others = 19, withFukuii = 1, bootstrapIsOurs = false)

  /** Mordor's case (SC-007): the bootstrap node is one of ours, and all of them run fukuii. */
  val ChainOf4: Shape = Shape(nodes = 900, others = 3, withFukuii = 3, bootstrapIsOurs = true)

  private val CrowdPerNetwork = 100
  private val HeadStart = 10.minutes

  final private class Setting(shape: Shape, tables: Tables, seed: Int):
    val random = new Random(seed)
    val network = new FakeDiscoveryNetwork(() => (20 + random.nextInt(180)).millis)

    private val contacts = (1 to shape.nodes).toVector.map { n =>
      contact(
        idOf(BigInt(256, random)),
        s"${20 + n / 62500}.${n / 250 % 250}.${n % 250}.1",
        chain = Option.when(n <= shape.others)(OurChain)
      )
    }
    val ours: Vector[Contact] = contacts.take(shape.others)
    // The nodes of our chain are there: the question is how to find them.
    private val alive = ours ++ contacts.drop(shape.others).filter(_ => random.nextInt(10) > 0)
    val bootstrap: Contact = if shape.bootstrapIsOurs then ours.head else alive.last

    private val crowds = (1 to shape.crowdNetworks).toVector.map { k =>
      (1 to CrowdPerNetwork).toVector.map { n =>
        val host = if k % 2 == 0 then f"2a01:$k%02x00:$n%x::1" else s"${90 + k}.${7 * k}.3.$n"
        contact(idOf(BigInt(256, random)), host, chain = Some(OurChain))
      }
    }
    val crowd: Vector[Contact] = crowds.flatten
    val crowdIds: Set[NodeId] = crowd.map(_.id).toSet

    /** What discv4 may come across: each node with the same chance. */
    val everybody: Vector[Contact] = alive ++ crowd

    /** Where the other nodes of our chain are, but not those nodes. */
    private val absent: Vector[Contact] = ours.flatMap { node =>
      val host = node.address.ip.getHostAddress
      val beside = host.take(host.lastIndexOf('.'))
      Vector(host, host, s"$beside.200", s"$beside.201")
        .map(contact(idOf(BigInt(256, random)), _, chain = Some(OurChain)))
    }

    private val byRecord = everybody.map(c => c.record.get -> c).toMap

    alive.zipWithIndex.foreach { case (node, n) =>
      // More than ten of one network are in no table.
      val others = random.shuffle(alive.filter(_ != node) ++ crowds.flatMap(random.shuffle(_).take(10)))
      if n < shape.withFukuii && tables != Tables.WithoutReserve then joinFukuii(node, others)
      else network.join(node, knownToGeth(node, others))
    }
    crowd.zipWithIndex.foreach { case (node, n) =>
      lazy val byDistance =
        (if n % 2 == 0 then crowd.filter(_ != node) else absent).groupBy(c => NodeId.logDistance(node.id, c.id))
      network.joinWith(node)(_.toVector.flatMap(byDistance.getOrElse(_, Vector.empty)))
    }
    contacts.filterNot(alive.contains).foreach(network.join(_).reaction = Reaction.Silent)

    private def knownToGeth(node: Contact, others: Vector[Contact]): Vector[Contact] =
      others
        .groupBy(c => NodeId.logDistance(node.id, c.id))
        .values
        .flatMap(
          _.groupBy(c => SourceNetwork.slash24(c.address.ip)).values.flatMap(_.take(2)).take(NodeTable.BucketSize)
        )
        .toVector

    private def joinFukuii(node: Contact, others: Vector[Contact]): Unit =
      val source = NodeTable.Source.Configured
      def answers(table: NodeTable, contact: Contact, times: Int): NodeTable =
        (1 to times).foldLeft(table)((t, _) => t.checked(contact, answered = true, 0L, random))
      val checks = if tables == Tables.New then 1 else NodeTable.LongAnswering + 2
      val full =
        others.foldLeft(NodeTable.empty(node.id))((t, c) => answers(t.add(c, source, 0L, random)._1, c, checks))
      val chain = others.filter(chainOf(_).contains(OurChain))
      val inOrder = if shape.crowdFirst then chain.sortBy(c => !crowdIds(c.id)) else chain
      // The nodes of our chain that it knows beside its table, as the service keeps them.
      val known = inOrder.foldLeft(DiscoveryService.State(full))(_.withOurs(_, DiscoveryService.Origin.Found, 0L))
      val table = inOrder.foldLeft(full) { (t, c) =>
        val proven = tables == Tables.Old && known.proven(c.id, DiscoveryService.ProvenAfter.toNanos).isDefined
        answers(t.addOurs(c, source, 0L, random, proven)._1, c, 1)
      }
      val asker = InetAddress.getByName("81.1.1.1")
      // Those among them that have answered for half an hour take their turns.
      var current = table
      var turnedAt = Duration.Zero: FiniteDuration
      network.joinWith(node) { distances =>
        val time = network.calls.last.at
        while time - turnedAt >= NodeTable.TurnInterval do
          turnedAt += NodeTable.TurnInterval
          val now = turnedAt.toNanos
          random.shuffle(inOrder.flatMap(c => known.proven(c.id, now)).filterNot(c => current.contains(c.id))).foreach {
            c => current = answers(current.addOurs(c, source, now, random, proven = true)._1, c, 1)
          }
        current.recordsFor(distances, 16, asker, random).toVector.map(byRecord)
      }

    private val environment = Environment(ofOurChain = nodes => IO.pure(nodes.filter(chainOf(_).contains(OurChain))))

    /** Keep all but the crowd, and perhaps the bootstrap node, silent for the first [[HeadStart]]. */
    val headStart: IO[Unit] =
      val silent = alive.filterNot(shape.bootstrapIsThere && _ == bootstrap)
      def all(reaction: Reaction) = IO(silent.foreach(c => network.peers(c.id).reaction = reaction))
      (all(Reaction.Silent) >> IO.sleep(HeadStart) >> all(Reaction.Answers)).whenA(shape.crowdFirst)

    def run[A](program: DiscoveryService => IO[A]): A =
      val start = StartingPoints(Vector(bootstrap.copy(record = None)))
      val service = DiscoveryService(LocalId, network, start, environment, random = new Random(seed))
      val controlSeed = Base64.getEncoder.encodeToString(seed.toString.getBytes)
      TestControl.executeEmbed(service.use(program), seed = Some(controlSeed)).unsafeRunSync()

  /** Whether the node would dial this one. */
  private def isCandidate(found: DiscoveryService.Found): Boolean =
    found.hasAnswered && chainOf(found.contact).contains(OurChain)

  private def pauseAfter(pause: FiniteDuration, foundOurs: Boolean, foundAny: Boolean): FiniteDuration =
    LookupPause.next(
      pause,
      if foundOurs then Yield.Candidate else if foundAny then Yield.Strangers else Yield.Nothing,
      min = 1.second
    )

  // ---- How long a search takes ----------------------------------------------

  /** Time until `wanted` nodes of our chain were found, and until all of them were. */
  final case class Outcome(time: FiniteDuration, timeForAll: FiniteDuration)

  def search(shape: Shape, wanted: Int, tables: Tables, seed: Int): Outcome =
    val setting = new Setting(shape, tables, seed)
    val all = setting.ours.map(_.id).toSet - setting.bootstrap.id
    def loop(
        service: DiscoveryService,
        seen: Set[(NodeId, Boolean)],
        pause: FiniteDuration,
        enough: Option[FiniteDuration]
    ): IO[Outcome] =
      for
        nodes <- service.lookup
        now <- IO.monotonic
        fresh = nodes.map(f => (f.contact.id, isCandidate(f))).filterNot(seen)
        nowSeen = seen ++ fresh
        found = nowSeen.collect { case (id, true) if all(id) => id }
        nextPause = pauseAfter(pause, fresh.exists(_._2), fresh.nonEmpty)
        reached = enough.orElse(Option.when(found.size >= wanted)(now))
        outcome <- reached match
          case Some(time) if found == all => IO.pure(Outcome(time, now))
          case _ if now > 2.days          => IO.raiseError(new AssertionError(s"only ${found.size} found, seed $seed"))
          case _                          => IO.sleep(nextPause) >> loop(service, nowSeen, nextPause, reached)
      yield outcome
    setting.run(service => loop(service, Set.empty, 1.second, None))

  // ---- What a crowd gets ----------------------------------------------------

  /** Parts of a whole, of 0 to 1.
    *
    * @param ofSeeds
    *   the first queries of a lookup that went to the crowd
    * @param ofLateSeeds
    *   the same, in the last 20 minutes
    * @param ofDialled
    *   the nodes to dial that are of the crowd
    * @param othersFound
    *   the other nodes of our chain that were dialled
    */
  final case class Share(ofSeeds: Double, ofLateSeeds: Double, ofDialled: Double, othersFound: Double)

  /** Half an hour in which all nodes we may dial are dialled, and all answer. */
  def withCrowd(shape: Shape, discv4: Boolean, seed: Int): Share =
    val setting = new Setting(shape, Tables.New, seed)
    import setting.{crowd, crowdIds, network, random}
    val start = if shape.crowdFirst then HeadStart else Duration.Zero
    val time = start + 30.minutes
    val dialled = mutable.LinkedHashSet.empty[NodeId]
    var tally = AddressLimits.Dialling.empty
    val seeds = mutable.ArrayBuffer.empty[(FiniteDuration, NodeId)]

    /** True if one of them is new. */
    def dial(service: DiscoveryService, nodes: Vector[Contact]): IO[Boolean] =
      nodes
        .filter(chainOf(_).contains(OurChain))
        .traverse { node =>
          val isNew = !dialled(node.id) && tally.hasRoom(node.address.ip)
          if !isNew then IO.pure(false)
          else
            dialled += node.id
            tally = tally.add(node.address.ip)
            service.connected(node.id).as(true)
        }
        .map(_.exists(identity))

    val strangers = mutable.Set.empty[NodeId]
    def lookups(service: DiscoveryService, pause: FiniteDuration): IO[Unit] =
      for
        before <- IO(network.calls.size)
        nodes <- service.lookup
        _ <- IO(
          seeds ++= network.calls
            .drop(before)
            .filter(_.kind == "findNode")
            .take(Lookup.Parallelism)
            .map(c => (c.at, c.to))
        )
        isNew <- dial(service, nodes.filter(isCandidate).map(_.contact))
        fresh <- IO(nodes.filterNot(isCandidate).count(f => strangers.add(f.contact.id)))
        next = pauseAfter(pause, isNew, fresh > 0)
        _ <- IO.sleep(next) >> lookups(service, next)
      yield ()

    def arrivals(service: DiscoveryService): IO[Unit] =
      (IO.sleep(200.millis) >> IO {
        val node = crowd(random.nextInt(crowd.size))
        service.arrived(node, node.udpAddress)
      }).foreverM.whenA(crowd.nonEmpty)

    /** discv4 finds 16 nodes at random each time, and offers all it knows. */
    def lookupsV4(service: DiscoveryService, known: Vector[Contact], pause: FiniteDuration): IO[Unit] =
      val met = Vector.fill(16)(setting.everybody(random.nextInt(setting.everybody.size)))
      val found = met.filter(c => network.peers(c.id).reaction == Reaction.Answers)
      val all = (known ++ found.filter(chainOf(_).contains(OurChain))).distinctBy(_.id)
      for
        _ <- service.offer(all, NodeTable.Source.Configured)
        isNew <- dial(service, found)
        next = LookupPause.next(pause, if isNew then Yield.Candidate else Yield.Nothing, min = 2.seconds)
        _ <- IO.sleep(next) >> lookupsV4(service, all, next)
      yield ()

    setting.run { service =>
      (
        setting.headStart,
        lookups(service, 1.second),
        arrivals(service),
        lookupsV4(service, Vector.empty, 2.seconds).whenA(discv4)
      ).parTupled.void
        .timeoutTo(time, IO.unit)
    }
    def share(ids: Iterable[NodeId]) = if ids.isEmpty then 0.0 else ids.count(crowdIds).toDouble / ids.size
    val late = seeds.filter(_._1 > start + 10.minutes)
    Share(
      share(seeds.map(_._2)),
      share(late.map(_._2)),
      share(dialled),
      setting.ours.count(c => dialled(c.id)).toDouble / setting.ours.size
    )

  // ---- The runs that compare ------------------------------------------------

  private def median[A: Ordering](values: Seq[A]): A = values.sorted.apply(values.size / 2)

  private val Seeds = 1 to 20

  private def compareTimes(name: String, shape: Shape, wanted: Int, tables: Tables): Unit =
    val outcomes = Seeds.map(search(shape, wanted, tables, _))
    def show(time: Outcome => FiniteDuration) =
      s"median ${median(outcomes.map(time)).toSeconds} s, at most ${outcomes.map(time).max.toSeconds} s"
    println(s"$name, $tables: $wanted found: ${show(_.time)}; all found: ${show(_.timeForAll)}")

  private def compareCrowds(base: Shape, name: String = ""): Unit =
    for networks <- List(0, 4, 8, 16) if networks > 0 || !base.crowdFirst; discv4 <- List(true, false) do
      val shape = base.copy(crowdNetworks = networks)
      val shares = (1 to 5).map(withCrowd(shape, discv4, _))
      def show(share: Share => Double) =
        f"${100 * median(shares.map(share))}%.0f %% (at most ${100 * shares.map(share).max}%.0f %%)"
      val parts = shares.map(100 * _.othersFound)
      val found = f"${median(parts)}%.0f %% (at least ${parts.min}%.0f %%)"
      println(
        s"${shape.others} other nodes, crowd of $networks networks$name, discv4 ${if discv4 then "on" else "off"}: " +
          s"seeds ${show(_.ofSeeds)}, after 10 minutes ${show(_.ofLateSeeds)}, dialled ${show(_.ofDialled)}, other nodes found $found"
      )

  def main(args: Array[String]): Unit =
    if args.isEmpty || args.contains("times") then
      Tables.values.foreach(compareTimes("chain of 20", ChainOf20, 10, _))
      Tables.values.foreach(compareTimes("chain of 4", ChainOf4, 2, _))
    if args.isEmpty || args.contains("crowds") then
      List(19, 200).foreach(n => compareCrowds(ChainOf20.copy(others = n)))
    if args.isEmpty || args.contains("first") then
      for others <- List(19, 200) do
        val first = ChainOf20.copy(others = others, crowdFirst = true)
        compareCrowds(first, " that came first, bootstrap node silent too")
        compareCrowds(first.copy(bootstrapIsThere = true), " that came first, bootstrap node of another chain")
        compareCrowds(
          first.copy(bootstrapIsThere = true, bootstrapIsOurs = true),
          " that came first, bootstrap node of our chain"
        )
      for networks <- List(0, 4, 8, 16); tables <- List(Tables.New, Tables.Old) do
        val shape = ChainOf4.copy(crowdNetworks = networks, crowdFirst = networks > 0)
        compareTimes(s"chain of 4 with a crowd of $networks networks", shape, 2, tables)
