package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{InetAddress, InetSocketAddress}

import scala.collection.mutable
import scala.concurrent.duration.*
import scala.util.Random

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.ethereum.{DiscoveryStats, EthereumNodeRecord}
import org.scalatest.Assertion
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.bits.BitVector

import ContactFixture.*
import DiscoveryService.{ArrivalPause, Environment, Origin, StartingPoints}
import FakeDiscoveryNetwork.Reaction

/** The service on virtual time, against nodes that answer without packets or keys. */
class DiscoveryServiceSpec extends AnyFlatSpec with Matchers:

  private val OurChain = 1

  /** A node in a network of its own. All are as far from us as can be, and the others at least 254 from number 1, so
    * that it is asked for them.
    */
  private def node(n: Int, chain: Option[Int] = None, seq: Long = 1L): Contact =
    val part = if n == 1 then 0 else 1 + n % 3
    contact(
      idOf(BigInt(2).pow(255) + BigInt(2).pow(253) * part + n),
      s"81.${n / 250}.${n % 250}.1",
      seq = seq,
      chain = chain
    )

  /** The same node as an `enode://` gives it. */
  private def bare(contact: Contact): Contact = contact.copy(record = None)

  private class Fixture(
      bootstrap: Vector[Contact] = Vector.empty,
      known: Vector[Contact] = Vector.empty,
      searches: Boolean = true
  ):
    val network = new FakeDiscoveryNetwork
    val stats = new DiscoveryStats
    // Who said where we are: those we asked first, and the others.
    val seenBy: mutable.Set[InetAddress] = mutable.Set.empty
    val seenByCallers: mutable.Set[InetAddress] = mutable.Set.empty
    var blocked: Set[InetAddress] = Set.empty
    // Those that contacted us over another protocol.
    var calledElsewhere: Set[PublicKey] = Set.empty
    def ofOurChain(nodes: Vector[Contact]): Vector[Contact] = nodes.filter(chainOf(_).contains(OurChain))

    def use(test: DiscoveryService => IO[Assertion]): Assertion =
      val environment = Environment(
        // It may throw instead of failing.
        ofOurChain = nodes =>
          val ours = ofOurChain(nodes)
          IO.pure(ours)
        ,
        isBlocked = address => blocked(address),
        onPong = (voter, us, isChosen) =>
          if us == FakeDiscoveryNetwork.Us then (if isChosen then seenBy else seenByCallers) += voter,
        hasCalled = key => calledElsewhere(key)
      )
      val program = DiscoveryService(
        LocalId,
        network,
        StartingPoints(bootstrap, known),
        environment,
        stats,
        new Random(7),
        searches
      ).use(test)
      TestControl.executeEmbed(program, seed = Some(FixedSeed)).unsafeRunSync()

  /** What it gives to a node on the internet, at any distance. */
  private def served(service: DiscoveryService): List[EthereumNodeRecord] =
    service.recordsFor((1 to 256).toList, 16, InetAddress.getByName("81.249.1.1"))

  private val FixedSeed = "MQ==" // the number 1 in Base64

  private def ids(contacts: Iterable[Contact]): Set[NodeId] = contacts.map(_.id).toSet

  extension (service: DiscoveryService)
    /** All that a lookup returns, whether or not it has answered. */
    private def lookupAll: IO[Vector[Contact]] = service.lookup.map(_.map(_.contact))

    /** Where the nodes are that a lookup returns and that may be dialled. */
    private def answered: IO[Map[NodeId, String]] =
      service.lookup.map(_.filter(_.hasAnswered).map(f => f.contact.id -> f.contact.address.ip.getHostAddress).toMap)

  behavior.of("DiscoveryService")

  it should "enrol with a bootstrap node known by key and address, and find the nodes it knows" in {
    val boot = node(1)
    val others = (2 to 9).map(n => node(n)).toVector
    val f = new Fixture(Vector(bare(boot)))
    f.network.join(boot, others)
    others.foreach(f.network.join(_))
    f.use { service =>
      for
        found <- service.lookupAll
        _ <- IO.sleep(1.minute) // until all are checked
        nodes <- service.nodes
      yield
        ids(found) shouldBe ids(others :+ boot)
        found.flatMap(_.record) should have size 9
        ids(nodes) shouldBe ids(others :+ boot)
        f.stats.table.bootnodes shouldBe 1
        f.stats.table.bootnodesAnswered shouldBe 1
        f.stats.table.nodes shouldBe 9
        f.stats.table.remembered.filter(_._2 > 0) shouldBe Map("table" -> 9)
    }
  }

  it should "return the nodes it knows with every lookup, each once, so that they can be dialled again" in {
    val boot = node(1)
    val others = (2 to 9).map(n => node(n)).toVector
    val f = new Fixture(Vector(boot))
    f.network.join(boot, others)
    others.foreach(f.network.join(_, Vector(boot)))
    f.use { service =>
      service.lookup >> IO.sleep(1.minute) >> service.lookupAll.replicateA(3).map { later =>
        later.foreach(_.map(_.id) should contain theSameElementsAs (others :+ boot).map(_.id))
        succeed
      }
    }
  }

  it should "say which nodes have answered at the address it gives, and know no others" in {
    val f = new Fixture(Vector(node(1)))
    val (there, moved) = (node(2, Some(OurChain)), node(3, Some(OurChain)))
    // Nodes that do not answer, at the addresses of others; the last one is a new record of a node that has answered.
    val absent = (30 to 33).map(n => contact(node(n).id, "81.0.2.1", chain = Some(OurChain))).toVector
    val elsewhere = contact(moved.id, "81.0.77.1", seq = 2L, chain = Some(OurChain))
    var named = Vector(there, moved) ++ absent
    f.network.join(node(1), named)
    List(there, moved).foreach(f.network.join(_))
    f.use { service =>
      for
        early <- service.lookup
        _ <- IO.sleep(5.seconds)
        first <- service.answered
        _ <- IO { named = Vector(there, elsewhere) ++ absent }
        _ <- service.connected(absent.head.id)
        later <- IO.sleep(1.minute) >> service.answered.replicateA(3)
        nodes <- service.nodes
      yield
        ids(early.map(_.contact)).intersect(ids(absent)) should not be empty
        ids(early.filter(_.hasAnswered).map(_.contact)).intersect(ids(absent)) shouldBe empty
        val expected = Vector(node(1), there, moved).map(c => c.id -> c.address.ip.getHostAddress).toMap
        first shouldBe expected
        later.foreach(all => expected.toSet should contain allElementsOf all.toSet)
        (later.flatten.toMap.keySet should contain).allOf(there.id, node(1).id)
        nodes.map(c => c.id -> c.address.ip.getHostAddress).toSet should contain noElementsOf
          (elsewhere +: absent).map(c => c.id -> c.address.ip.getHostAddress)
        f.stats.table.nodes should be > 0
    }
  }

  it should "return a node that others named as one that answered once it shakes hands with us" in {
    val f = new Fixture(Vector(node(1)))
    val (named, elsewhere) = (node(2, Some(OurChain)), node(3, Some(OurChain)))
    f.network.join(node(1), Vector(named, elsewhere))
    f.use { service =>
      for
        before <- service.answered
        _ <- IO {
          service.arrived(named, named.udpAddress)
          // Its record does not name the address it comes from.
          service.arrived(elsewhere, new InetSocketAddress("81.9.9.9", 30303))
        }
        _ <- IO.sleep(ArrivalPause + 100.millis)
        after <- service.answered
      yield
        before.keySet shouldBe Set(node(1).id)
        after.keySet shouldBe Set(node(1).id, named.id)
    }
  }

  it should "enrol again when there is no node to ask, so that a late bootstrap node is found" in {
    val f = new Fixture(Vector(node(1)))
    f.network.join(node(1), Vector(node(2))).reaction = Reaction.Silent
    f.use { service =>
      for
        early <- service.lookup
        answeredEarly = f.stats.table.bootnodesAnswered
        _ <- IO { f.network.peers(node(1).id).reaction = Reaction.Answers }
        late <- service.lookupAll
      yield
        early shouldBe empty
        answeredEarly shouldBe 0
        ids(late) shouldBe ids(Vector(node(1), node(2)))
    }
  }

  /** Look for nodes for this long, as while the node wants peers. */
  private def searchFor(time: FiniteDuration)(service: DiscoveryService): IO[Unit] =
    (service.lookup >> IO.sleep(10.seconds)).foreverM.timeoutTo(time, IO.unit)

  it should "start a lookup from a bootstrap node of any chain every minute, each in turn, also if the table is full" in {
    val bootstrap = Vector(node(1), node(2))
    val f = new Fixture(bootstrap)
    val others = (100 until 126).map(n => node(n)).toVector
    val ours = node(20, Some(OurChain))
    bootstrap.foreach(f.network.join(_, Vector(ours)).reaction = Reaction.Silent)
    (others :+ ours).foreach(f.network.join(_, others))
    def asked = f.network.calls.filter(c => c.kind == "findNode" && ids(bootstrap)(c.to)).toVector
    f.use { service =>
      for
        _ <- service.offer(others, NodeTable.Source.Configured)
        _ <- IO.sleep(1.minute)
        _ <- searchFor(10.minutes)(service)
        full = f.stats.table.nodes
        inVain = asked.size
        _ <- IO(bootstrap.foreach(b => f.network.peers(b.id).reaction = Reaction.Answers))
        _ <- searchFor(DiscoveryService.MaxBootstrapPause)(service)
        nodes <- service.nodes
        before = asked.size
        _ <- searchFor(5.minutes)(service)
      yield
        full shouldBe NodeTable.BucketSize
        // Both at once, then after 1, 2 and 4 minutes.
        inVain should ((be >= 6).and(be <= 8))
        ids(nodes) should contain(ours.id)
        val later = asked.drop(before)
        later.map(_.to).toSet shouldBe ids(bootstrap)
        later.zip(later.tail).foreach { case (one, next) =>
          next.to should not be one.to
          next.at - one.at should be <= 1.minute
        }
        later.size should be >= 5
    }
  }

  it should "take a bootstrap node of our chain back that was gone for a while" in {
    val boot = node(1, Some(OurChain))
    val f = new Fixture(Vector(bare(boot)))
    val others = (100 until 126).map(n => node(n)).toVector
    (boot +: others).foreach(f.network.join(_, others))
    f.use { service =>
      for
        _ <- service.offer(others, NodeTable.Source.Configured)
        _ <- searchFor(1.minute)(service)
        early <- service.nodes
        _ <- IO { f.network.peers(boot.id).reaction = Reaction.Silent }
        _ <- searchFor(10.minutes)(service)
        gone <- service.nodes
        _ <- IO { f.network.peers(boot.id).reaction = Reaction.Answers }
        // Before all bootstrap nodes are asked again.
        _ <- searchFor(DiscoveryService.MaxBootstrapPause + 1.minute)(service)
        back <- service.nodes
      yield
        ids(early) should contain(boot.id)
        ids(gone) should not contain boot.id
        ids(back) should contain(boot.id)
    }
  }

  it should "give the next bootstrap node its turn at once if one does not answer" in {
    val nodes = (1 to 3).map(node(_)).toVector
    def at(time: FiniteDuration) = time.toNanos
    val (first, one) = DiscoveryService.BootstrapTurn().take(nodes, at(1.hour))
    val (second, two) = first.take(nodes, at(1.hour))
    List(one, two).flatten shouldBe nodes.take(2)
    // The answer of another one does not count.
    second.answered(nodes(0).id, at(1.hour)) shouldBe second
    val answered = second.answered(nodes(1).id, at(1.hour))
    answered.take(nodes, at(1.hour + 14.seconds))._2 shouldBe None
    answered.take(nodes, at(1.hour + 15.seconds))._2 shouldBe Some(nodes(2))
    // A round without an answer, then longer and longer pauses.
    def pauses(turn: DiscoveryService.BootstrapTurn, now: FiniteDuration, rounds: Int): List[FiniteDuration] =
      if rounds == 0 then Nil
      else
        val after = nodes.foldLeft(turn)((t, _) => t.take(nodes, now.toNanos)._1)
        val due = after.dueAt.get.nanos
        (due - now) :: pauses(after, due, rounds - 1)
    pauses(DiscoveryService.BootstrapTurn(), 1.hour, 6) shouldBe List(1, 2, 4, 8, 8, 8).map(_.minutes)
    DiscoveryService.BootstrapTurn().take(Vector.empty, 0L)._2 shouldBe None
  }

  it should "enrol with the nodes of the last run if no bootstrap node answers" in {
    val f = new Fixture(Vector(node(1)), known = Vector(bare(node(2))))
    f.network.join(node(2), Vector(node(3)))
    f.use(_.lookupAll.map(found => ids(found) shouldBe ids(Vector(node(2), node(3)))))
  }

  it should "ask nodes found elsewhere at a fixed rate, those of our chain first, and each once" in {
    val f = new Fixture(Vector(node(1)))
    f.network.join(node(1))
    val strangers = (10 to 19).map(n => node(n)).toVector
    val ours = (20 to 22).map(n => node(n, Some(OurChain))).toVector
    // Every other stranger speaks discv4 only.
    (strangers.zipWithIndex.collect { case (c, i) if i % 2 == 0 => c } ++ ours).foreach(f.network.join(_))
    f.use { service =>
      for
        _ <- service.lookup
        _ <- service.offer(strangers ++ ours, NodeTable.Source.Configured)
        _ <- IO.sleep(20.seconds)
        _ <- service.offer(strangers ++ ours, NodeTable.Source.Configured)
        _ <- IO.sleep(20.seconds)
        nodes <- service.nodes
      yield
        val asked = f.network.calls.filter(c => c.kind == "requestEnr" && c.to != node(1).id).toVector
        asked.take(3).map(_.to).toSet shouldBe ids(ours)
        asked should have size 13
        asked.sliding(2).foreach(pair => (pair(1).at - pair(0).at) should be >= DiscoveryService.OfferInterval)
        ids(nodes) should contain allElementsOf ids(ours)
        nodes should have size 9
    }
  }

  it should "drop a node that does not answer PINGs, and never one it could not ask" in {
    val f = new Fixture(Vector(node(1)))
    val (silent, unsendable) = (node(2), node(3))
    f.network.join(node(1), Vector(silent, unsendable))
    f.network.join(unsendable).reaction = Reaction.Unsendable
    f.use { service =>
      for
        _ <- service.lookup
        _ <- IO.sleep(2.minutes)
        nodes <- service.nodes
        pings = f.network.to(unsendable.id).count(_.kind == "ping")
      yield
        ids(nodes) shouldBe Set(node(1).id)
        f.stats.table.nodes shouldBe 2
        // Each time it was given back, or it would have been asked once only.
        pings should be > 5
    }
  }

  it should "let nodes that contact us in after enrolment only, and only from the address in their record" in {
    val f = new Fixture(Vector(node(1)))
    // Silent, so enrolment takes the 700 ms of a request.
    f.network.join(node(1)).reaction = Reaction.Silent
    val (there, elsewhere) = (node(2, Some(OurChain)), node(3, Some(OurChain)))
    List(there, elsewhere).foreach(f.network.join(_))
    f.use { service =>
      for
        _ <- IO {
          service.arrived(there, there.udpAddress) shouldBe true
          service.arrived(elsewhere, new InetSocketAddress("81.9.9.9", 30303)) shouldBe true
        }
        _ <- IO.sleep(600.millis + ArrivalPause)
        before <- service.nodes
        _ <- IO.sleep(200.millis)
        after <- service.nodes
        servedBefore = served(service)
        _ <- IO.sleep(5.seconds)
      yield
        before shouldBe empty
        ids(after) shouldBe Set(there.id)
        // Only once it has answered a request of ours.
        servedBefore shouldBe empty
        served(service) shouldBe List(there.record.get)
    }
  }

  it should "pass on a node that we contacted first once it has answered a PING at the address in its record" in {
    val f = new Fixture(Vector(bare(node(1)), bare(node(2))))
    f.network.join(node(1))
    // Behind a router: the record says another address than the one it answers at.
    f.network.join(contact(node(2).id, "81.200.1.1"))
    f.use { service =>
      for
        _ <- service.lookup
        _ <- IO.sleep(1.minute)
        nodes <- service.nodes
      yield
        ids(nodes) shouldBe ids(Vector(node(1), node(2)))
        nodes.find(_.id == node(2).id).map(_.address.ip) shouldBe Some(node(2).address.ip)
        f.network.to(node(2).id).count(_.kind == "ping") should be > 1
        served(service) shouldBe List(node(1).record.get)
        f.seenBy.toSet shouldBe Set(node(1).address.ip, node(2).address.ip)
    }
  }

  it should "only check the nodes that contact it if it is not to search" in {
    val f = new Fixture(Vector(node(1)), Vector(node(2)), searches = false)
    val visitor = node(3, Some(OurChain))
    f.network.join(node(1), Vector(node(4)))
    f.network.join(visitor, Vector(node(4)))
    List(node(2), node(4)).foreach(f.network.join(_))
    f.use { service =>
      for
        _ <- IO(service.arrived(visitor, visitor.udpAddress))
        _ <- IO.sleep(ArrivalPause - 1.milli)
        early = f.network.calls.size
        _ <- IO.sleep(1.hour)
      yield
        // It gets the answer to its own request first.
        early shouldBe 0
        served(service) shouldBe List(visitor.record.get)
        f.seenByCallers.toSet shouldBe Set(visitor.address.ip)
        f.seenBy shouldBe empty
        f.network.calls.map(_.to).toSet shouldBe Set(visitor.id)
        f.network.calls.map(_.kind).toSet shouldBe Set("ping")
    }
  }

  it should "remember that a node contacted us first, from that moment on and also if the table has no room for it" in {
    val f = new Fixture(Vector(node(1)))
    // Silent, so enrolment takes a while.
    f.network.join(node(1)).reaction = Reaction.Silent
    // All in one network, which is more than the table takes.
    val callers = (1 to NodeTable.MaxPerNetwork + 2).toVector.map(n => contact(node(10 + n).id, s"82.1.1.$n"))
    f.use { service =>
      for
        _ <- IO((callers :+ node(1)).foreach(c => service.arrived(c, c.udpAddress)))
        atOnce = callers.filter(c => service.isCaller(c.id))
        _ <- IO.sleep(1.minute)
      yield
        atOnce shouldBe callers
        f.stats.table.nodes should be < callers.size
        callers.filter(c => service.isCaller(c.id)) shouldBe callers
        // One that we ask in any case.
        service.isCaller(node(1).id) shouldBe false
    }
  }

  it should "forget the first callers when there are too many" in {
    val ids = (0 to DiscoveryService.MaxCallers).map(idAt(200, _))
    val state = ids.foldLeft(DiscoveryService.State(NodeTable.empty(LocalId)))(_.withCaller(_))
    state.callers should have size DiscoveryService.MaxCallers.toLong
    state.isCaller(ids.head) shouldBe false
    state.isCaller(ids.last) shouldBe true
  }

  it should "remember that a node contacted us over another protocol, also when that has forgotten it" in {
    val f = new Fixture
    val caller = node(1).copy(publicKey = PublicKey(BitVector.high(512)))
    val other = node(2)
    List(caller, other).foreach(f.network.join(_))
    f.calledElsewhere = Set(caller.publicKey)
    f.use { service =>
      for
        _ <- service.offer(Vector(caller, other), NodeTable.Source.Configured)
        _ <- IO.sleep(1.minute)
        _ <- IO { f.calledElsewhere = Set.empty }
        before = f.network.to(caller.id).count(_.kind == "ping")
        _ <- IO.sleep(1.hour)
      yield
        before should be > 0
        f.network.to(caller.id).count(_.kind == "ping") should be > before
        f.seenByCallers.toSet shouldBe Set(caller.address.ip)
        f.seenBy.toSet shouldBe Set(other.address.ip)
        service.isCaller(caller.id) shouldBe true
        service.isCaller(other.id) shouldBe false
    }
  }

  it should "stop giving a node to others when it no longer answers" in {
    val f = new Fixture(searches = false)
    val visitor = node(3)
    f.network.join(visitor)
    f.use { service =>
      for
        _ <- IO(service.arrived(visitor, visitor.udpAddress))
        _ <- IO.sleep(1.minute)
        before = served(service)
        _ <- IO(f.network.peers.remove(visitor.id))
        _ <- IO.sleep(10.minutes)
      yield
        before shouldBe List(visitor.record.get)
        served(service) shouldBe empty
    }
  }

  it should "fetch a record when a PONG tells of a newer one" in {
    val f = new Fixture(Vector(node(1)))
    val peer = f.network.join(node(1))
    f.use { service =>
      for
        _ <- service.lookup
        _ <- IO { peer.contact = node(1, seq = -1L) } // the highest, as it is unsigned
        _ <- IO.sleep(1.minute)
        nodes <- service.nodes
      yield
        nodes.flatMap(_.record).map(_.content.seq) shouldBe Vector(-1L)
        f.network.to(node(1).id).count(_.kind == "requestEnr") shouldBe 2
    }
  }

  it should "start every lookup with nodes of our own chain, in turn" in {
    val f = new Fixture(Vector(node(1)))
    f.network.join(node(1))
    val ours = (20 to 29).map(n => node(n, Some(OurChain))).toVector
    ours.foreach(f.network.join(_))
    def asked(service: DiscoveryService): IO[Set[NodeId]] =
      for
        before <- IO(f.network.calls.size)
        _ <- service.lookup
      // The queries it sends at once: seeds go before all others.
      yield f.network.calls.drop(before).filter(_.kind == "findNode").take(Lookup.Parallelism).map(_.to).toSet
    f.use { service =>
      for
        _ <- service.offer(ours, NodeTable.Source.Configured)
        _ <- IO.sleep(10.seconds)
        first <- asked(service)
        second <- asked(service)
      yield
        first.subsetOf(ids(ours)) shouldBe true
        second.subsetOf(ids(ours)) shouldBe true
        (first ++ second) should have size 6
    }
  }

  it should "find a place for a node of our own chain when the table has no room, check it at once, and forget one that is gone" in {
    val f = new Fixture(Vector(node(1)))
    val crowd = (100 until 126).map(n => node(n)).toVector
    val ours = node(20, Some(OurChain))
    f.network.join(node(1), crowd)
    (crowd :+ ours).foreach(f.network.join(_))
    f.use { service =>
      for
        // Two answers of 16, so the bucket is full.
        _ <- service.offer(crowd, NodeTable.Source.Configured)
        _ <- IO.sleep(30.seconds)
        _ <- service.offer(Vector(ours), NodeTable.Source.Configured)
        _ <- IO.sleep(2.seconds)
        full = f.stats.table.nodes
        kept <- service.nodes
        _ <- IO(f.network.peers.remove(ours.id))
        _ <- IO.sleep(10.minutes) >> service.lookup.replicateA_(3)
        gone <- service.nodes
      yield
        full shouldBe NodeTable.BucketSize
        f.seenBy should contain(ours.address.ip)
        ids(kept) should contain(ours.id)
        ids(gone) should not contain ours.id
    }
  }

  it should "find a place among nodes that have answered for long once a node of our own chain has done so for half an hour" in {
    val f = new Fixture(Vector(node(1)))
    val others = (100 until 126).map(n => node(n)).toVector
    val ours = node(20, Some(OurChain))
    // Useful nodes, whatever they are asked for, so that none loses its place.
    (node(1) +: others :+ ours).foreach(f.network.joinWith(_)(_ => others))
    def search(lookups: Int)(service: DiscoveryService) =
      (service.lookup >> IO.sleep(5.minutes)).replicateA_(lookups) >> IO(f.stats.table)
    f.use { service =>
      for
        _ <- service.offer(others, NodeTable.Source.Configured)
        _ <- IO.sleep(2.hours)
        _ <- service.offer(Vector(ours), NodeTable.Source.Configured)
        early <- search(5)(service)
        late <- search(2)(service)
      yield
        (early.nodes, early.withEth) shouldBe (NodeTable.BucketSize, 0)
        (late.nodes, late.withEth) shouldBe (NodeTable.BucketSize, 1)
    }
  }

  it should "give a node a turn in the full table once it has answered for half an hour, also if another of its network is known" in {
    val f = new Fixture(Vector(node(1)))
    val others = (100 until 126).map(n => node(n)).toVector
    val known = node(20, Some(OurChain))
    // In the network of the known one, so it has no place among the nodes that lookups start from.
    val second = contact(node(21).id, "81.0.20.2", chain = Some(OurChain))
    var isThere = false
    (node(1) +: others :+ known :+ second).foreach {
      f.network.joinWith(_)(_ => if isThere then second +: others else others)
    }
    def hasPlace(lookups: Int)(service: DiscoveryService): IO[Boolean] =
      (service.lookup >> IO.sleep(1.minute) >> service.nodes.map(ids(_)(second.id)))
        .replicateA(lookups)
        .map(_.contains(true))
    f.use { service =>
      for
        _ <- service.offer(others, NodeTable.Source.Configured)
        _ <- IO.sleep(2.hours)
        _ <- service.offer(Vector(known), NodeTable.Source.Configured)
        _ <- IO.sleep(1.minute)
        _ <- IO { isThere = true }
        _ <- service.offer(Vector(second), NodeTable.Source.Configured)
        early <- hasPlace(lookups = 28)(service)
        late <- hasPlace(lookups = 25)(service)
      yield (early, late) shouldBe (false, true)
    }
  }

  it should "let a node of our chain prove that it answers for long also without a place among the known ones" in {
    import DiscoveryService.{MaxWaiting, Origin, ProvenAfter, WaitingTime}
    val places = Origin.Found.places
    def met(state: DiscoveryService.State, nodes: Seq[Contact], at: FiniteDuration) =
      nodes.foldLeft(state)(_.withOurs(_, Origin.Found, at.toNanos))
    val nodes = (1 to places + MaxWaiting + 1).map(n => node(n, Some(OurChain)))
    val late = nodes(places)
    val full = met(DiscoveryService.State(NodeTable.empty(LocalId)), nodes, 1.hour)
    full.ours.map(_.contact) shouldBe nodes.take(places)
    full.waiting.map(_.contact) shouldBe nodes.slice(places, places + MaxWaiting)
    def isProven(state: DiscoveryService.State, at: FiniteDuration) = state.proven(late.id, at.toNanos).isDefined
    isProven(full, 1.hour + ProvenAfter - 1.second) shouldBe false
    isProven(full, 1.hour + ProvenAfter) shouldBe true
    // Seen again, it does not begin anew; no lookup starts with it.
    val again = met(full, Seq(late), 1.hour + 20.minutes)
    isProven(again, 1.hour + ProvenAfter) shouldBe true
    again.takeSeeds(_ => true, new Random(1))._2.map(_.id) should not contain late.id
    // With a place it keeps its time.
    val withPlace = met(full.withoutOurs(Set(nodes.head.id)), Seq(late), 1.hour + 20.minutes)
    withPlace.ours.map(_.contact.id) should contain(late.id)
    withPlace.waiting.map(_.contact.id) should not contain late.id
    isProven(withPlace, 1.hour + ProvenAfter) shouldBe true
    // It is forgotten if it does not answer, or is not of our chain any more.
    val silent = (1 to DiscoveryService.MaxOursFailures).foldLeft(full)((s, _) => s.withOursAnswer(late.id, false))
    isProven(silent, 1.hour + ProvenAfter) shouldBe false
    isProven(full.withoutOurs(Set(late.id)), 1.hour + ProvenAfter) shouldBe false
    // Others have their chance when the time is over, and it begins anew.
    isProven(met(full, Seq(late), 1.hour + WaitingTime), 1.hour + WaitingTime) shouldBe false
    met(full, Seq(nodes.last), 1.hour + WaitingTime).waiting.map(_.contact) shouldBe Vector(nodes.last)
  }

  it should "send nothing to a blocked address, and return none" in {
    val f = new Fixture(Vector(node(1), node(2)))
    f.network.join(node(1), Vector(node(3), node(4)))
    f.network.join(node(2))
    f.network.join(node(3))
    f.network.join(node(4))
    f.blocked = Set(node(2).address.ip, node(3).address.ip)
    f.use { service =>
      for
        found <- service.lookupAll
        _ <- service.offer(Vector(node(2)), NodeTable.Source.Configured)
        _ <- IO(service.arrived(node(3), node(3).udpAddress))
        _ <- IO.sleep(1.minute)
        _ = f.blocked += node(4).address.ip // blocked while it has a place
        before = f.network.to(node(4).id).size
        _ <- IO.sleep(2.minutes)
        nodes <- service.nodes
      yield
        ids(found) shouldBe ids(Vector(node(1), node(4)))
        f.network.to(node(2).id) shouldBe empty
        f.network.to(node(3).id) shouldBe empty
        before should be > 0
        f.network.to(node(4).id) should have size before.toLong
        ids(nodes) shouldBe Set(node(1).id)
    }
  }

  it should "stop all it started, at any time" in {
    val f = new Fixture()
    f.network.join(node(1), Vector(node(2), node(3)))
    def run(time: FiniteDuration) =
      DiscoveryService(LocalId, f.network, StartingPoints(Vector(node(1))), random = new Random(1))
        .use(service => service.lookup.background.surround(IO.sleep(time)))
        .flatMap(_ => IO(f.network.calls.size))
        .flatMap(before => IO.sleep(2.hours) >> IO(f.network.calls.size shouldBe before))
    // During enrolment, during a check of a silent node, and later.
    val program = List(10.millis, 1.second, 3.seconds, 40.minutes).traverse_(run)
    TestControl.executeEmbed(program).unsafeRunSync()
  }

  it should "stay bounded, whatever it is given" in {
    val f = new Fixture(Vector(node(1)))
    f.network.join(node(1)).reaction = Reaction.Silent
    f.use { service =>
      for
        accepted <- IO((1 to 1000).count(n => service.arrived(node(n), node(n).udpAddress)))
        _ <- service.offer((1 to 5000).map(n => node(n)).toVector, NodeTable.Source.Configured)
        _ <- IO.sleep(1.hour)
      yield
        accepted shouldBe DiscoveryService.MaxArrivals
        val offered = f.network.calls.filter(c => c.kind == "requestEnr" && c.to != node(1).id)
        offered.size should be <= DiscoveryService.MaxOffers + 10
    }
  }

  it should "start each lookup with nodes of every origin" in {
    val random = new Random(1)
    def ours(from: Int) = (from until from + 5).map(n => node(n, Some(OurChain)))
    val origins = List(Origin.Kept -> ours(10), Origin.Given -> ours(20), Origin.Found -> ours(30))
    val inTable = ours(40).map(_.id).toSet
    val table = ours(40).foldLeft(NodeTable.empty(LocalId))(_.addOurs(_, NodeTable.Source.Configured, 0L, random)._1)
    val start = origins.foldLeft(DiscoveryService.State(table)) { case (state, (origin, contacts)) =>
      contacts.foldLeft(state)(_.withOurs(_, origin, 0L))
    }
    val (end, seeds) = (1 to 5).foldLeft((start, Vector.empty[Vector[Contact]])) { case ((state, all), _) =>
      val (next, seeds) = state.takeSeeds(_ => true, random)
      (next, all :+ seeds)
    }
    seeds.foreach { some =>
      some should have size Lookup.MaxSeeds
      (inTable :: origins.map((_, contacts) => ids(contacts))).foreach(part => some.count(c => part(c.id)) shouldBe 1)
    }
    // Others each time.
    origins.foreach((_, contacts) => ids(seeds.flatten) should contain allElementsOf ids(contacts))
    end.ours should have size start.ours.size.toLong
  }

  it should "take half of the nodes it starts with from the peers we connected to, if there are any" in {
    val random = new Random(1)
    def ours(from: Int, count: Int) = (from until from + count).map(n => node(n, Some(OurChain)))
    val origins = List(Origin.Given -> ours(20, 20), Origin.Found -> ours(50, 20))
    val start = origins.foldLeft(DiscoveryService.State(NodeTable.empty(LocalId))) { case (state, (origin, contacts)) =>
      contacts.foldLeft(state)(_.withOurs(_, origin, 0L))
    }
    def fromPeers(peers: Seq[Contact]): Seq[Int] =
      val connected = peers.foldLeft(start)((state, c) => state.withConnected(c.id, 0L).withOurs(c, Origin.Found, 0L))
      val (_, counts) = (1 to 20).foldLeft((connected, Vector.empty[Int])) { case ((state, all), _) =>
        val (next, seeds) = state.takeSeeds(_ => true, random)
        seeds should have size Lookup.MaxSeeds
        (next, all :+ seeds.count(c => ids(peers)(c.id)))
      }
      counts.distinct
    fromPeers(Nil) shouldBe Seq(0)
    fromPeers(ours(100, 1)) shouldBe Seq(1)
    // More only if one of them is also the next of its origin.
    fromPeers(ours(100, 5)).min shouldBe DiscoveryService.SeedsFromPeers
  }

  it should "keep a place for a node we connected to, also if it answers later only" in {
    val f = new Fixture(Vector(node(1)))
    f.network.join(node(1))
    // They fill the places of their origin.
    val crowd = (100 until 100 + Origin.Given.places).map(n => node(n, Some(OurChain))).toVector
    val (early, late) = (node(2, Some(OurChain)), node(3, Some(OurChain)))
    (crowd ++ Vector(early, late)).foreach(f.network.join(_))
    def seeds(service: DiscoveryService): IO[Set[NodeId]] =
      service.lookupAll.map(found => ids(found.filter(c => c.id == early.id || c.id == late.id)))
    f.use { service =>
      for
        _ <- service.lookup
        _ <- service.offer(crowd, NodeTable.Source.Configured)
        _ <- IO.sleep(20.seconds)
        _ <- service.connected(early.id)
        _ <- service.offer(Vector(early, late), NodeTable.Source.Configured)
        _ <- IO.sleep(5.seconds)
        _ <- service.lookup
        // From here on, only those that a lookup starts from or finds are returned.
        before = f.network.calls.size
        _ <- seeds(service).replicateA_(3)
      yield f.network.calls.drop(before).count(c => c.kind == "findNode" && c.to == early.id) shouldBe 3
    }
  }

  it should "leave out the nodes that the limits of the table refuse" in {
    val f = new Fixture(Vector(node(1)))
    val near = (11 to 19).map(n => contact(node(n).id, s"82.1.1.$n")).toVector
    f.network.join(node(1), near)
    (near :+ node(5)).foreach(f.network.join(_))
    f.use { service =>
      for
        found <- service.lookupAll
        _ <- IO(near.foreach(c => service.arrived(c, c.udpAddress)))
        _ <- IO(service.arrived(node(5), node(5).udpAddress))
        _ <- service.offer(near, NodeTable.Source.Configured)
        _ <- IO.sleep(10.seconds)
        later <- service.lookupAll
      yield
        found.count(near.contains) shouldBe NodeTable.MaxPerNetworkInBucket
        later.count(near.contains) shouldBe NodeTable.MaxPerNetworkInBucket
        ids(later) should contain(node(5).id)
    }
  }

  it should "go on if it cannot tell which nodes are of our chain" in {
    var fails = true
    val f = new Fixture(Vector(node(1)), known = Vector(node(3))):
      override def ofOurChain(nodes: Vector[Contact]): Vector[Contact] =
        if fails then throw new IllegalStateException("no head") else super.ofOurChain(nodes)
    val ours = node(2, Some(OurChain))
    List(node(1), node(3), node(4), ours).foreach(f.network.join(_))
    f.use { service =>
      for
        _ <- service.lookup
        _ <- service.offer(Vector(ours), NodeTable.Source.Configured)
        _ <- IO(service.arrived(node(4), node(4).udpAddress))
        _ <- IO.sleep(1.minute)
        without <- service.nodes
        asked = f.network.to(node(1).id).count(_.kind == "requestEnr")
        _ <- IO.sleep(DiscoveryService.RefreshInterval * 2)
        refreshed = f.network.to(node(1).id).count(_.kind == "requestEnr")
        // Those we knew before are not forgotten for it.
        _ <- IO { fails = false }
        _ <- IO.sleep(DiscoveryService.OfferMemory)
        _ <- service.offer(Vector(ours), NodeTable.Source.Configured) >> IO.sleep(5.seconds) >> service.lookup
        _ <- IO { fails = true }
        before = f.network.to(ours.id).count(_.kind == "findNode")
        _ <- service.lookup.replicateA_(3)
        after = f.network.to(ours.id).count(_.kind == "findNode")
      yield
        ids(without) should contain allElementsOf ids(Vector(node(1), node(3), node(4)))
        refreshed should be >= asked + 2
        after should be >= before + 3
    }
  }

  "The nodes of our own chain" should "be few of one network, and the memory of offers bounded" in {
    val empty = DiscoveryService.State(NodeTable.empty(LocalId))
    def add(state: DiscoveryService.State, contacts: Seq[Contact], origin: Origin) =
      contacts.foldLeft(state)(_.withOurs(_, origin, 0L))
    def near(network: Int) = (1 to 20).map(n => contact(idAt(256, 100 * network + n), s"82.1.$network.$n"))
    add(empty, near(1), Origin.Found).ours should have size 1
    add(empty, Seq.fill(5)(near(1).head), Origin.Found).ours should have size 1
    // One address has one, whatever ids it goes by.
    val oneHost = (1 to 20).map(n => contact(idAt(256, n), "82.1.1.1"))
    add(empty, oneHost, Origin.Given).ours should have size 1
    // Each origin has its own places.
    val far = (1 to 300).map(n => node(n)).grouped(100).toVector
    val found = add(empty, far(0), Origin.Found)
    found.ours should have size Origin.Found.places.toLong
    val all = add(add(found, far(1), Origin.Given), far(2), Origin.Kept)
    all.ours.groupMapReduce(_.origin)(_ => 1)(_ + _) shouldBe Origin.values.map(o => o -> o.places).toMap
    all.ours should have size DiscoveryService.MaxOurs.toLong
    // Bootstrap nodes come from our own settings.
    all.withOurs(near(1).head, Origin.Given, 0L, isBootstrap = true).ours.last.contact shouldBe near(1).head
    // One that moves counts where it is now.
    val moved = add(empty, near(1).take(1) :+ node(7), Origin.Found)
      .withOurs(contact(node(7).id, "82.1.1.9", seq = 2L), Origin.Found, 0L)
    moved.ours.map(_.contact) shouldBe near(1).take(1)

    def offer(c: Contact) = DiscoveryService.Offer(c, NodeTable.Source.Configured)
    val waiting = empty.withOffers(near(1).toVector.map(offer), near(2).toVector.map(offer), 0L)
    waiting.preferred should have size 4
    waiting.others should have size 4
    // Those that others named do not count for those we know from elsewhere.
    val named = empty.withOffers(near(1).toVector.map(offer(_).copy(origin = Origin.Found)), Vector.empty, 0L)
    named
      .withOffers(near(1).toVector.drop(8).map(offer), Vector.empty, 0L)
      .preferred
      .groupMapReduce(_.origin)(_ => 1)(
        _ + _
      ) shouldBe Map(Origin.Found -> 4, Origin.Given -> 4)
    val published = near(1).toVector.map(DiscoveryService.Offer(_, NodeTable.Source.Published))
    empty.withOffers(published, Vector.empty, 0L).preferred should have size 20
    val offers = (1 to 6000).map(n => DiscoveryService.Offer(node(n), NodeTable.Source.Configured))
    val state = offers.zipWithIndex.foldLeft(empty) { case (s, (offer, at)) =>
      s.withOffers(Vector.empty, Vector(offer), at.toLong).takeOffer(at.toLong)._1
    }
    state.offered.size should be <= DiscoveryService.MaxOffersRemembered
    state.offered.keySet should contain(offers.last.contact.id)
    empty
      .report((1 to 3000).map(n => node(n)).toVector)
      .unreported should have size DiscoveryService.MaxUnreported.toLong
  }
