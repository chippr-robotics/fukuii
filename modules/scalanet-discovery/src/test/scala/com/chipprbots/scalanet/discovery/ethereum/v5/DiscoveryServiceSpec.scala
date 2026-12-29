package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{InetAddress, InetSocketAddress}

import scala.collection.mutable
import scala.concurrent.duration.*
import scala.util.Random

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import com.chipprbots.scalanet.discovery.ethereum.DiscoveryStats
import org.scalatest.Assertion
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import ContactFixture.*
import DiscoveryService.{Environment, StartingPoints}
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

  private class Fixture(bootstrap: Vector[Contact] = Vector.empty, known: Vector[Contact] = Vector.empty):
    val network = new FakeDiscoveryNetwork
    val stats = new DiscoveryStats
    val live: mutable.Set[NodeId] = mutable.Set.empty
    var blocked: Set[InetAddress] = Set.empty

    def use(test: DiscoveryService => IO[Assertion]): Assertion =
      val environment = Environment(
        ofOurChain = nodes => IO(nodes.filter(chainOf(_).contains(OurChain))),
        isBlocked = address => blocked(address),
        onLive = contact => live += contact.id
      )
      val program = DiscoveryService(
        LocalId,
        network,
        StartingPoints(bootstrap, known),
        environment,
        stats,
        new Random(7)
      ).use(test)
      TestControl.executeEmbed(program, seed = Some(FixedSeed)).unsafeRunSync()

  private val FixedSeed = "MQ==" // the number 1 in Base64

  private def ids(contacts: Iterable[Contact]): Set[NodeId] = contacts.map(_.id).toSet

  behavior.of("DiscoveryService")

  it should "enrol with a bootstrap node known by key and address, and find the nodes it knows" in {
    val boot = node(1)
    val others = (2 to 9).map(n => node(n)).toVector
    val f = new Fixture(Vector(bare(boot)))
    f.network.join(boot, others)
    others.foreach(f.network.join(_))
    f.use { service =>
      for
        found <- service.lookup
        nodes <- service.nodes
      yield
        ids(found) shouldBe ids(others :+ boot)
        found.flatMap(_.record) should have size 9
        ids(nodes) shouldBe ids(others :+ boot)
        f.stats.table.bootnodes shouldBe 1
        f.stats.table.bootnodesAnswered shouldBe 1
        f.stats.table.nodes shouldBe 9
    }
  }

  it should "return the nodes it knows with every lookup, each once, so that they can be dialled again" in {
    val boot = node(1)
    val others = (2 to 9).map(n => node(n)).toVector
    val f = new Fixture(Vector(boot))
    f.network.join(boot, others)
    others.foreach(f.network.join(_, Vector(boot)))
    f.use { service =>
      service.lookup >> IO.sleep(1.minute) >> service.lookup.replicateA(3).map { later =>
        later.foreach(_.map(_.id) should contain theSameElementsAs (others :+ boot).map(_.id))
        succeed
      }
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
        late <- service.lookup
      yield
        early shouldBe empty
        answeredEarly shouldBe 0
        ids(late) shouldBe ids(Vector(node(1), node(2)))
    }
  }

  it should "enrol with the nodes of the last run if no bootstrap node answers" in {
    val f = new Fixture(Vector(node(1)), known = Vector(bare(node(2))))
    f.network.join(node(2), Vector(node(3)))
    f.use(_.lookup.map(found => ids(found) shouldBe ids(Vector(node(2), node(3)))))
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
        ids(nodes) shouldBe ids(Vector(node(1), unsendable))
        // Each time it was given back, or it would have been asked once only.
        pings should be > 5
    }
  }

  it should "let nodes that contact us in after enrolment only, and only from the address in their record" in {
    val f = new Fixture(Vector(node(1)))
    // Silent, so enrolment takes the 700 ms of a request.
    f.network.join(node(1)).reaction = Reaction.Silent
    val (honest, elsewhere) = (node(2), node(3))
    List(honest, elsewhere).foreach(f.network.join(_))
    f.use { service =>
      for
        _ <- IO {
          service.arrived(honest, honest.udpAddress) shouldBe true
          service.arrived(elsewhere, new InetSocketAddress("81.9.9.9", 30303)) shouldBe true
        }
        _ <- IO.sleep(600.millis)
        before <- service.nodes
        _ <- IO.sleep(200.millis)
        after <- service.nodes
        liveBefore = f.live.toSet
        _ <- IO.sleep(5.seconds)
      yield
        before shouldBe empty
        ids(after) shouldBe Set(honest.id)
        liveBefore shouldBe empty
        f.live.toSet shouldBe Set(honest.id)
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
        f.live.toSet shouldBe Set(node(1).id)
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
        f.live should contain(ours.id)
        ids(kept) should contain(ours.id)
        ids(gone) should not contain ours.id
    }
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
        found <- service.lookup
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
        f.network.calls.count(_.kind == "requestEnr") should be <= DiscoveryService.MaxOffers + 10
    }
  }

  "The nodes of our own chain" should "be few of one network, and the memory of offers bounded" in {
    val empty = DiscoveryService.State(NodeTable.empty(LocalId))
    val near = (1 to 20).map(n => contact(idAt(256, n), s"81.1.1.$n"))
    near.foldLeft(empty)(_.withOurs(_)).ours should have size DiscoveryService.MaxOursPerNetwork.toLong
    val far = (1 to 100).map(n => node(n))
    far.foldLeft(empty)(_.withOurs(_)).ours should have size DiscoveryService.MaxOurs.toLong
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
