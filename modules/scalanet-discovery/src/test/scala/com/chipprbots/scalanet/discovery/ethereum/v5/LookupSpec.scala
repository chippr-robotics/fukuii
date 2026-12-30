package com.chipprbots.scalanet.discovery.ethereum.v5

import scala.annotation.tailrec
import scala.util.Random

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import ContactFixture.*

class LookupSpec extends AnyFlatSpec with Matchers:

  /** Each in a network of its own. */
  private def node(id: BigInt): Contact =
    val n = (id % (70 * 62500)).toInt
    contact(idOf(id), s"${20 + n / 62500}.${n / 250 % 250}.${n % 250}.1")
  private def value(id: NodeId): BigInt = BigInt(1, id.bytes.toArray)
  private def ids(contacts: Iterable[Contact]): List[BigInt] = contacts.map(c => value(c.id)).toList

  /** Run to the end, answering the queries in flight in random order. Returns the lookup and how many it sent. */
  private def run(lookup: Lookup, random: Random)(answer: Lookup.Query => Option[Seq[Contact]]): (Lookup, Int) =
    @tailrec def loop(lookup: Lookup, waiting: Vector[Lookup.Query], sent: Int): (Lookup, Int) =
      val (started, queries) = lookup.next
      val inFlight = waiting ++ queries
      started.inFlight.size shouldBe inFlight.size
      inFlight.size should be <= 3
      started.closest.size should be <= 16
      if inFlight.isEmpty then
        started.isDone shouldBe true
        (started, sent)
      else
        val query = inFlight(random.nextInt(inFlight.size))
        val after = answer(query) match
          case Some(nodes) => started.answered(query.contact.id, nodes)._1
          case None        => started.failed(query.contact.id)
        loop(after, inFlight.filterNot(_ == query), sent + queries.size)
    loop(lookup, Vector.empty, 0)

  behavior.of("Lookup")

  it should "ask for three distances, counted from the queried node" in {
    def distances(target: BigInt, node: BigInt) = Lookup.distances(idOf(target), idOf(node))
    val top = BigInt(2).pow(255)
    distances(0, top) shouldBe List(256, 255, 254)
    distances(0, top / 2) shouldBe List(255, 256, 254)
    distances(top, top + 128) shouldBe List(8, 9, 7)
    distances(5, 7) shouldBe List(2, 3, 1)
    distances(5, 4) shouldBe List(1, 2, 3)
    distances(5, 5) shouldBe List(0, 1, 2)
  }

  it should "start with the three closest nodes, and with a new one for each outcome" in {
    val (lookup, first) = Lookup(LocalId, idOf(0), (1 to 20).map(n => node(n)), Nil).next
    ids(lookup.closest) shouldBe (1 to 16).map(BigInt(_)).toList
    ids(first.map(_.contact)) shouldBe List(1, 2, 3).map(BigInt(_))
    lookup.next._2 shouldBe empty
    ids(lookup.failed(idOf(2)).next._2.map(_.contact)) shouldBe List(BigInt(4))
    ids(lookup.answered(idOf(1), Nil)._1.next._2.map(_.contact)) shouldBe List(BigInt(4))
  }

  it should "be done at once without a node to start from" in {
    Lookup(LocalId, idOf(7), Nil, Nil).isDone shouldBe true
    Lookup(LocalId, idOf(7), Seq(node(0)), Nil).isDone shouldBe true // only ourselves
  }

  it should "take from an answer only new nodes at the distances asked for, each once" in {
    // The target is 1; node 9 is at distance 4 from it, so nodes at 4, 5 and 3 from node 9 are asked for.
    val (lookup, queries) = Lookup(LocalId, idOf(1), Seq(node(9)), Nil).next
    queries.map(_.distances) shouldBe List(List(4, 5, 3))
    // 0 is ourselves, 8 is at distance 1, 100 at 7; the others fit.
    val (after, found) = lookup.answered(idOf(9), Seq(9, 0, 8, 100, 2, 2, 20, 12).map(n => node(n)))
    ids(found) shouldBe List(2, 12, 20).map(BigInt(_))
    ids(after.closest) shouldBe List(2, 9, 12, 20).map(BigInt(_))
    after.answered(idOf(9), Seq(node(3))) shouldBe ((after, Nil)) // nobody waits for this one
    lookup.answered(idOf(77), Seq(node(3))) shouldBe ((lookup, Nil))
  }

  it should "end when nothing closer comes, having found the closest nodes of a whole network" in {
    (1 to 10).foreach { seed =>
      val random = new Random(seed.toLong)
      val network = Vector.fill(900)(node(BigInt(256, random)))
      // Each node knows up to 16 nodes at each distance from itself, as a real table does.
      val tables = network.map { owner =>
        val byDistance = random.shuffle(network.filterNot(_ == owner)).groupBy(c => NodeId.logDistance(owner.id, c.id))
        owner.id -> byDistance.view.mapValues(_.take(16)).toMap
      }.toMap
      val target = idOf(BigInt(256, random))
      val (lookup, sent) = run(Lookup(LocalId, target, network.take(3), Nil), random) { query =>
        Some(query.distances.flatMap(d => tables(query.contact.id).getOrElse(d, Nil)).take(48))
      }
      withClue(s"seed $seed: ") {
        val closest = network.sorted(using Contact.byDistanceTo(target)).take(16)
        lookup.closest.count(closest.contains) should be >= 15
        lookup.closest.head shouldBe closest.head
        sent should be < Lookup.MaxQueries
      }
    }
  }

  it should "ask the seeds first, however far they are, and a few of them only" in {
    val far = (1 to 9).map(n => node(BigInt(2).pow(255) + n))
    val seeds = node(0) +: far.head +: far // ourselves and a duplicate do not count
    val lookup = Lookup(LocalId, idOf(0), (1 to 20).map(n => node(n)), seeds)
    ids(lookup.next._2.map(_.contact)) shouldBe ids(far.take(3))
    val (done, sent) = run(lookup, new Random(1))(_ => None)
    far.count(c => done.asked(c.id)) shouldBe Lookup.MaxSeeds
    sent shouldBe Lookup.ResultSize + Lookup.MaxSeeds
    done.closest.size shouldBe Lookup.ResultSize

    // They are asked where made-up nodes use up all queries, and in place of some of those.
    val (flooded, all) =
      run(Lookup(idOf(BigInt(2).pow(256) - 1), idOf(0), Seq(node(BigInt(2).pow(254))), far), new Random(1)) { query =>
        val closer = BigInt(2).pow(value(query.contact.id).bitLength - 1)
        Some((1 to 100).map(n => node(closer - n)))
      }
    all shouldBe Lookup.MaxQueries
    far.count(c => flooded.asked(c.id)) shouldBe Lookup.MaxSeeds
  }

  it should "send few queries to one address and to one network, whatever nodes it is told of" in {
    def queries(host: Int => String): Int =
      // All answers name nodes at such addresses, each closer to the target than the one before.
      val start = contact(idOf(BigInt(2).pow(255)), host(0))
      val (_, sent) = run(Lookup(idOf(BigInt(2).pow(256) - 1), idOf(0), Seq(start), Nil), new Random(1)) { query =>
        val closer = BigInt(2).pow(value(query.contact.id).bitLength - 1)
        Some((1 to 100).map(n => contact(idOf(closer - n), host(n))))
      }
      sent
    queries(_ => "5.6.7.8") should be <= 2
    queries(n => s"5.6.7.${1 + n}") should be <= 8
    queries(n => s"2a01:4f8:1:$n::1") should be <= 8
    queries(n => s"2a01:4f8:1:1::${1 + n}") should be <= 2
    // A test network may be on one host.
    queries(_ => "127.0.0.1") shouldBe Lookup.MaxQueries
  }

  it should "keep room among the closest nodes for other networks" in {
    val crowd = (1 to 100).map(n => contact(idOf(n), s"5.6.7.$n"))
    val others = (201 to 230).map(n => node(n))
    val closest = Lookup(LocalId, idOf(0), others ++ crowd, Nil).closest
    ids(closest) shouldBe ((1 to 2) ++ (201 to 214)).map(BigInt(_)).toList
    // As many as come if there is no network but the local one.
    val local = (1 to 100).map(n => contact(idOf(n), "127.0.0.1"))
    Lookup(LocalId, idOf(0), local, Nil).closest should have size Lookup.ResultSize
  }

  it should "not take a local address from a node that is not local" in {
    val local = contact(idOf(2), "192.168.1.1")
    def found(host: String) =
      Lookup(LocalId, idOf(1), Seq(contact(idOf(9), host)), Nil).next._1.answered(idOf(9), Seq(local))._2
    found("5.6.7.8") shouldBe empty
    found("192.168.1.2") shouldBe List(local)
  }

  it should "end when nobody answers" in {
    val (lookup, sent) = run(Lookup(LocalId, idOf(0), (1 to 40).map(n => node(n)), Nil), new Random(1))(_ => None)
    sent shouldBe 16
    lookup.closest.size shouldBe 16
  }

  it should "stay bounded when peers make up ever closer nodes" in {
    val random = new Random(1)
    // Each answer has 1,000 nodes, at a distance we ask for, closer to the target, 0, than the node that gives it.
    val start = BigInt(2).pow(255)
    val (lookup, sent) = run(Lookup(idOf(BigInt(2).pow(256) - 1), idOf(0), Seq(node(start)), Nil), random) { query =>
      val closer = BigInt(2).pow(value(query.contact.id).bitLength - 1)
      Some((1 to 1000).map(n => node(closer - n)))
    }
    sent shouldBe Lookup.MaxQueries
    lookup.seen.size should be <= 2 + Lookup.MaxQueries * Lookup.ResultSize
  }
