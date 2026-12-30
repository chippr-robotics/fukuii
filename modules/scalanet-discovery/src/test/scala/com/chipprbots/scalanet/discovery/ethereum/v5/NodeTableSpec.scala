package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.{InetAddress, InetSocketAddress}

import scala.util.Random

import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord.Keys
import com.chipprbots.scalanet.discovery.ethereum.RejectReason
import com.chipprbots.scalanet.peergroup.InetAddressOps.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scodec.bits.ByteVector

import ContactFixture.*
import NodeTable.{Added, Source}

class NodeTableSpec extends AnyFlatSpec with Matchers:

  private val Wan = InetAddress.getByName("9.9.9.9")
  private val Lan = InetAddress.getByName("192.168.1.9")
  private val Loopback = InetAddress.getByName("127.0.0.1")

  /** From the node itself, at the address it is at. */
  private def inbound(contact: Contact): Source = Source.Inbound(contact.udpAddress)

  private class Fixture(seed: Long = 1L):
    val random = new Random(seed)
    var table: NodeTable = NodeTable.empty(LocalId)
    var now = 0L

    def add(contact: Contact, source: Source = Source.Configured): Added =
      val (next, added) = table.add(contact, source, now, random)
      table = next
      added

    def addOurs(contact: Contact, proven: Boolean = false): Added =
      val (next, added) = table.addOurs(contact, Source.Configured, now, random, proven)
      table = next
      added

    def check(contact: Contact, answered: Boolean): Unit =
      table = table.checked(contact, answered, now, random)

    def addLive(contact: Contact): Unit =
      add(contact) shouldBe Added.Entry
      check(contact, answered = true)

    /** A bucket full of live nodes, each in a network of its own. */
    def fillBucket(distance: Int): Seq[Contact] =
      val nodes = (1 to NodeTable.BucketSize).map(n => contact(idAt(distance, n), s"5.$n.1.1"))
      nodes.foreach(addLive)
      nodes

    def findNode(contact: Contact, useful: Boolean): Unit =
      table = table.findNodeAnswered(contact, useful, now, random)

    def served(distances: Set[Int], asker: InetAddress = Wan, limit: Int = 1000): Int =
      table.recordsFor(distances.toSeq, limit, asker, random).size

  /** The caps, counted here without the table's help. */
  private def checkCaps(table: NodeTable): Unit =
    table.buckets.size shouldBe 17
    // Counted by /24, for IPv4 and IPv6 alike.
    def largestNetwork(slots: Vector[NodeTable.Slot]): Int =
      slots
        .map(_.contact.address.ip)
        .filterNot(_.isLAN)
        .groupBy(ip => (ip.getAddress.length, ByteVector(ip.getAddress.take(3))))
        .values
        .map(_.size)
        .maxOption
        .getOrElse(0)
    table.buckets.foreach { bucket =>
      bucket.entries.size should be <= 16
      bucket.replacements.size should be <= 10
      if bucket.entries.size < 16 then bucket.replacements shouldBe empty
      largestNetwork(bucket.all) should be <= 2
    }
    val all = table.buckets.flatMap(_.all)
    largestNetwork(all) should be <= 10
    all.map(_.contact.id).distinct.size shouldBe all.size
    table.unsettledDueAt.isDefined shouldBe table.entries.exists(!_.settled)
    table.settledDueAt.isDefined shouldBe table.entries.exists(_.settled)
    ()

  behavior.of("NodeTable")

  it should "keep all its caps whatever is added, checked and removed" in {
    (1 to 20).foreach { seed =>
      new Fixture(seed.toLong):
        // Few enough ids and networks that nodes move, come back and compete for the same places.
        def host(): String =
          val (a, b, c) = (random.nextInt(3), random.nextInt(3), random.nextInt(250) + 1)
          random.nextInt(5) match
            case 0 => s"10.0.0.$c"
            case 1 => s"5.$c.$b.1"
            case 2 => s"2a00:$a:$b:$a::$c"
            case 3 => s"2a00:1:$c:$b::1"
            case _ => s"5.6.$b.$c"
        def distance(): Int = if random.nextBoolean() then 256 - random.nextInt(3) else 1 + random.nextInt(256)

        (1 to 600).foreach { step =>
          val someone = contact(
            idAt(math.max(distance(), 10), random.nextInt(60)),
            host(),
            port = 30000 + random.nextInt(2),
            seq = random.nextInt(5).toLong
          )
          random.nextInt(7) match
            case 0 =>
              now += random.nextInt(2000) * 1_000_000L
              val (next, due) = table.takeDue(now, random)
              table = next
              due.foreach(check(_, answered = random.nextBoolean()))
            case 1 => add(someone, inbound(someone))
            case 2 => addOurs(someone, proven = random.nextBoolean())
            case _ => add(someone)
          if step % 20 == 0 then withClue(s"seed $seed, step $step: ")(checkCaps(table))
        }
        withClue(s"seed $seed: ")(table.size should be > 30)
    }
  }

  it should "not let one network push out live nodes, or take more than its part" in {
    // Different networks; the last one a provider's whole IPv6 block.
    val crowds = List[Random => String](
      r => s"6.6.6.${1 + r.nextInt(254)}",
      r => s"2a06:6:6:6::${1 + r.nextInt(9999)}",
      r => s"2a06:6:${1 + r.nextInt(9999)}::1"
    )
    crowds.zipWithIndex.foreach { case (host, i) =>
      new Fixture(i.toLong):
        val settled = fillBucket(256) ++ fillBucket(255) :+ contact(idAt(254, 1), "7.7.7.7")
        addLive(settled.last)
        (1 to 5000).foreach { n =>
          val someone = contact(idAt(256 - random.nextInt(30), 1000 + n), host(random), seq = n.toLong)
          val source = if random.nextBoolean() then Source.Configured else inbound(someone)
          add(someone, source)
        }
        settled.foreach(c => table.contains(c.id) shouldBe true)
        table.liveCount shouldBe settled.size
        val others = table.buckets.flatMap(_.all).filterNot(s => settled.exists(_.id == s.contact.id))
        withClue(s"crowd $i: ")(others.size shouldBe 10)
        checkCaps(table)
    }
  }

  it should "give up to half of a full bucket to nodes of our own chain, and name them first" in new Fixture:
    val strangers = fillBucket(256)
    val ours = (1 to 12).map(n => contact(idAt(256, 100 + n), s"8.$n.1.1"))
    // A node that is known to wait for a place can still take one.
    add(ours.head) shouldBe Added.Replacement
    ours.map(addOurs(_)) shouldBe List.fill(8)(Added.Entry) ++ List.fill(4)(Added.Replacement)
    table.size shouldBe NodeTable.BucketSize
    checkCaps(table)
    // Not given to others before they answered a PING.
    served(Set(256)) shouldBe 8
    ours.take(8).foreach(check(_, answered = true))
    val first = table.recordsFor(Seq(256), 8, Wan, random)
    first.toSet shouldBe ours.take(8).flatMap(_.record).toSet
    // After a fork they are like all others.
    table = table.withoutOurs(ours.map(_.id).toSet)
    table.ours shouldBe empty
    table.recordsFor(Seq(256), 8, Wan, random).toSet should not be first.toSet
    strangers.count(s => table.contains(s.id)) shouldBe 8

  it should "hold nodes of our own chain to the limits of a network" in new Fixture:
    fillBucket(256)
    (1 to 5).map(n => addOurs(contact(idAt(256, 100 + n), s"8.8.8.$n"))).count(_ == Added.Entry) shouldBe 1
    checkCaps(table)

  it should "give one network one reserved place in a bucket and three in all" in new Fixture:
    (253 to 256).foreach(fillBucket)
    def reserved(network: Int): Seq[Added] = for distance <- 253 to 256; n <- 1 to 2
    yield addOurs(contact(idAt(distance, 100 * network + n), s"8.8.$network.${distance - 240 + 100 * n}"))
    reserved(1).count(_ == Added.Entry) shouldBe 3
    table.buckets.map(_.entries.count(_.ours)).max shouldBe 1
    // Another network has its own share, and so has every node of the local network.
    reserved(2).count(_ == Added.Entry) shouldBe 3
    (1 to 6).map(n => addOurs(contact(idAt(256, 500 + n), s"10.0.0.$n"))) shouldBe List.fill(6)(Added.Entry)
    checkCaps(table)

  it should "push out a node that has answered for long only for one that has done so too" in new Fixture:
    val strangers = fillBucket(256)
    // All but the last have answered often.
    strangers.init.foreach(c => (1 to 5).foreach(_ => check(c, answered = true)))
    addOurs(contact(idAt(256, 101), "8.1.1.1")) shouldBe Added.Entry
    strangers.filterNot(c => table.contains(c.id)) shouldBe List(strangers.last)
    val another = contact(idAt(256, 102), "8.2.1.1")
    addOurs(another) shouldBe Added.Replacement
    strangers.count(c => table.contains(c.id)) shouldBe strangers.size - 1
    addOurs(another, proven = true) shouldBe Added.Entry
    strangers.count(c => table.contains(c.id)) shouldBe strangers.size - 2

  it should "let the last of its reserved places go round among the nodes that have answered for long" in new Fixture:
    fillBucket(256)
    val holders = (1 to 8).map(n => contact(idAt(256, 100 + n), s"8.$n.1.1"))
    holders.foreach(addOurs(_) shouldBe Added.Entry)
    def isIn(c: Contact): Boolean = table.ours.exists(_.id == c.id)
    val others = (1 to 4).map(n => contact(idAt(256, 200 + n), s"9.$n.1.1"))
    addOurs(others(0)) shouldBe Added.Replacement
    addOurs(others(0), proven = true) shouldBe Added.Entry
    // Not before its time is over.
    addOurs(others(1), proven = true) shouldBe Added.Replacement
    now += NodeTable.TurnInterval.toNanos
    addOurs(others(1)) shouldBe Added.Unchanged
    addOurs(others(1), proven = true) shouldBe Added.Entry
    isIn(others(1)) shouldBe true
    (holders ++ others).filter(isIn) shouldBe holders.init :+ others(1)
    // A network has one reserved place, which goes round too.
    val near = contact(idAt(256, 300), "8.1.1.2")
    now += NodeTable.TurnInterval.toNanos
    addOurs(near, proven = true) shouldBe Added.Entry
    (holders ++ others :+ near).filter(isIn) shouldBe holders.tail.init :+ others(1) :+ near
    checkCaps(table)

  it should "reserve a place only where a node of our own chain has answered" in new Fixture:
    fillBucket(256)
    val (before, after) = (contact(idAt(256, 20), "7.1.1.1"), contact(idAt(256, 20), "7.2.2.2", seq = 2L))
    addOurs(before) shouldBe Added.Entry
    table.ours shouldBe Vector(before)
    // Its newer record comes from others: it has not answered there.
    add(after) shouldBe Added.Updated
    table.ours shouldBe empty
    table.isLive(after) shouldBe false
    addOurs(before)
    table.ours shouldBe empty
    addOurs(after)
    table.ours shouldBe Vector(after)

  it should "let one IPv6 provider push out two waiting nodes of a bucket at most" in new Fixture:
    fillBucket(256)
    val waiting = (1 to 10).map(n => contact(idAt(256, 100 + n), s"8.$n.1.1"))
    waiting.foreach(add(_) shouldBe Added.Replacement)
    (1 to 1000).foreach(n => add(contact(idAt(256, 1000 + n), f"2a06:6:$n::1")))
    waiting.count(w => table.buckets.last.replacements.exists(_.contact.id == w.id)) shouldBe 8

  it should "take a node that contacts us only at the address it does so from" in new Fixture:
    val wan = contact(idAt(256, 1), "5.6.7.8")
    val lan = contact(idAt(256, 2), "192.168.1.1")
    def from(host: String, port: Int = 30303) = Source.Inbound(new InetSocketAddress(InetAddress.getByName(host), port))
    List(from("5.6.7.9"), from("5.6.7.8", 30304), from("192.168.1.1")).foreach { source =>
      withClue(source)(add(wan, source) shouldBe Added.Refused(RejectReason.Address))
    }
    add(lan, from("5.6.7.8")) shouldBe Added.Refused(RejectReason.Address)
    // An address that is not the one in the record.
    add(wan.copy(address = lan.address), from("192.168.1.1")) shouldBe Added.Refused(RejectReason.Address)
    table.size shouldBe 0
    add(wan, from("5.6.7.8")) shouldBe Added.Entry
    add(lan, from("192.168.1.1")) shouldBe Added.Entry
    // An address in the record that it cannot have there counts for none.
    add(contact(idAt(256, 3), "5.6.7.10").copy(record = lan.record), from("5.6.7.10")) shouldBe Added.Entry
    // Nor does a node we know move to an address it is not seen at.
    add(contact(wan.id, "192.168.1.2", seq = 2), from("5.6.7.8")) shouldBe Added.Refused(RejectReason.Address)

  it should "take local addresses from local nodes and our settings only" in new Fixture:
    val lan = contact(idAt(256, 1), "192.168.1.1")
    val loopback = contact(idAt(256, 2), "127.0.0.1")
    val refused = Added.Refused(RejectReason.Address)
    add(lan, Source.Relayed(Wan)) shouldBe refused
    add(lan, Source.Published) shouldBe refused
    add(loopback, Source.Relayed(Lan)) shouldBe refused
    add(lan, Source.Relayed(Lan)) shouldBe Added.Entry
    add(loopback, Source.Relayed(Loopback)) shouldBe Added.Entry
    add(contact(idAt(256, 3), "10.0.0.1"), Source.Configured) shouldBe Added.Entry
    add(contact(idAt(256, 4), "5.6.7.8"), Source.Relayed(Wan)) shouldBe Added.Entry
    add(contact(idAt(256, 5), "5.6.8.8"), Source.Published) shouldBe Added.Entry
    add(contact(idAt(256, 6), "5.6.9.8").copy(record = None), Source.Relayed(Wan)) shouldBe refused

  it should "drop a node that fails FINDNODE five times in a row, if its bucket can spare it" in new Fixture:
    val nodes = (1 to 4).map(n => contact(idAt(256, n), s"5.$n.1.1"))
    nodes.take(3).foreach(addLive)
    val failing = nodes.head
    (1 to 7).foreach(_ => findNode(failing, useful = false))
    table.contains(failing.id) shouldBe true // one of three
    addLive(nodes(3))
    findNode(failing, useful = true)
    (1 to 4).foreach(_ => findNode(failing, useful = false))
    findNode(contact(failing.id, "5.9.9.9"), useful = false) // another address says nothing about this one
    table.contains(failing.id) shouldBe true
    findNode(failing, useful = false)
    table.contains(failing.id) shouldBe false
    table.size shouldBe 3

  it should "not limit the nodes of the local network, except by the size of a bucket" in new Fixture:
    (1 to 40)
      .map(n => add(contact(idAt(256, n), "172.17.0.2", port = 30000 + n)))
      .groupBy(identity)
      .view
      .mapValues(_.size)
      .toMap shouldBe Map(Added.Entry -> 16, Added.Replacement -> 24)

  it should "refuse itself and addresses nobody can use" in new Fixture:
    add(contact(LocalId, "5.6.7.8")) shouldBe Added.Unchanged
    List("0.0.0.0", "224.0.0.1", "255.255.255.255", "192.0.2.1", "::", "ff02::1", "2001:db8::1").foreach { host =>
      withClue(host)(add(contact(idAt(256, 1), host)) shouldBe Added.Refused(RejectReason.Address))
    }
    add(contact(idAt(256, 1), "5.6.7.8", port = 0)) shouldBe Added.Refused(RejectReason.Address)
    table.size shouldBe 0
    table.nextDueAt shouldBe None

  it should "keep all distances up to 240 in one bucket" in new Fixture:
    List(1, 100, 239, 240, 241, 256).foreach(d => add(contact(idAt(d, 0), s"5.${d % 256}.1.1")))
    table.buckets.map(_.entries.size) shouldBe Vector(4, 1) ++ Vector.fill(14)(0) :+ 1

  it should "take over a newer record only, unless the node itself brings it" in new Fixture:
    val node = idAt(256, 1)
    addLive(contact(node, "5.6.7.8", seq = 5))
    add(contact(node, "5.6.7.9", seq = 5)) shouldBe Added.Unchanged
    add(contact(node, "5.6.7.9", seq = 4)) shouldBe Added.Unchanged
    val withoutRecord = contact(node, "5.6.7.8", seq = 5).copy(record = None)
    add(withoutRecord) shouldBe Added.Unchanged
    add(withoutRecord, inbound(withoutRecord)) shouldBe Added.Refused(RejectReason.Address)
    served(Set(256)) shouldBe 1

    add(contact(node, "5.6.7.8", seq = 6)) shouldBe Added.Updated
    served(Set(256)) shouldBe 1 // the same address, which is checked
    add(contact(node, "5.6.7.9", seq = -1)) shouldBe Added.Updated // an unsigned number, the highest there is
    served(Set(256)) shouldBe 0
    val moved = contact(node, "5.6.7.10", seq = 1)
    add(moved, inbound(moved)) shouldBe Added.Updated
    table.entries.map(_.contact.address.ip.getHostAddress) shouldBe Vector("5.6.7.10")

  it should "keep a node where it was if the network it moves to is full" in new Fixture:
    val node = contact(idAt(256, 1), "5.6.7.8")
    addLive(node)
    (2 to 3).foreach(n => add(contact(idAt(256, n), s"6.6.6.$n")) shouldBe Added.Entry)
    add(contact(node.id, "6.6.6.1", seq = 2)) shouldBe Added.Refused(RejectReason.Limit)
    served(Set(256)) shouldBe 1
    add(contact(idAt(256, 2), "6.6.6.9", seq = 2)) shouldBe Added.Updated // its own place does not count

  it should "replace a node that has used up its checks" in new Fixture:
    val nodes = fillBucket(256)
    val waiting = contact(idAt(256, 100), "8.8.8.8")
    add(waiting) shouldBe Added.Replacement
    (2 to 9).foreach(_ => check(nodes.head, answered = true))
    check(nodes.head, answered = false) // 9 checks, then 3
    check(nodes.head, answered = false) // 1
    table.contains(nodes.head.id) shouldBe true
    table.contains(waiting.id) shouldBe false
    check(nodes.head, answered = false)
    table.contains(nodes.head.id) shouldBe false
    table.contains(waiting.id) shouldBe true
    table.liveCount shouldBe 15 // the replacement is not checked yet

  it should "ignore the result of a check at an address the node has left" in new Fixture:
    val before = contact(idAt(256, 1), "5.6.7.8")
    add(before)
    add(contact(before.id, "5.6.7.9", seq = 2)) shouldBe Added.Updated
    check(before, answered = true)
    table.liveCount shouldBe 0
    check(before, answered = false)
    table.size shouldBe 1

  it should "check new nodes within 3 seconds, others within 9, and none twice at once" in new Fixture:
    table.takeDue(now, random)._2 shouldBe empty
    val nodes = (1 to 3).map(n => contact(idAt(256, n), s"5.$n.1.1"))
    nodes.foreach(add(_))
    val taken = (1 to 3).flatMap { _ =>
      val due = table.nextDueAt.getOrElse(fail("nothing is due"))
      due - now should ((be >= 0L).and(be < NodeTable.UnsettledInterval.toNanos))
      if due > now then table.takeDue(due - 1, random)._2 shouldBe empty
      now = due
      val (next, contacts) = table.takeDue(now, random)
      table = next
      contacts
    }
    taken.toSet shouldBe nodes.toSet
    now += NodeTable.UnsettledInterval.toNanos
    table.takeDue(now, random)._2 shouldBe empty

    nodes.foreach(check(_, answered = true))
    val first = table.nextDueAt.getOrElse(fail("nothing is due"))
    first - now should ((be >= 0L).and(be < NodeTable.SettledInterval.toNanos))
    table.takeDue(first, random)._2.size shouldBe 1

    // A failed check puts a node back among those to check soon.
    check(nodes.head, answered = true)
    check(nodes.head, answered = true)
    check(nodes.head, answered = false)
    table.unsettledDueAt should not be empty

  it should "serve live nodes at the distances asked for only" in new Fixture:
    addLive(contact(idAt(256, 1), "5.1.1.1"))
    addLive(contact(idAt(200, 1), "5.2.1.1"))
    addLive(contact(idAt(100, 1), "5.3.1.1"))
    add(contact(idAt(256, 2), "5.4.1.1")) shouldBe Added.Entry
    served(Set(256)) shouldBe 1
    served(Set(200)) shouldBe 1 // the node at 100 is in the same bucket
    served(Set(100, 200, 256)) shouldBe 3
    served(Set(100, 200, 256), limit = 2) shouldBe 2
    served(Set(0, 255, 257, -1)) shouldBe 0

  it should "serve distances in the order asked, and each at random" in new Fixture:
    val far = fillBucket(256).flatMap(_.record)
    val near = (1 to 5).map(n => contact(idAt(255, n), s"6.$n.1.1"))
    near.foreach(addLive)
    def answer(distances: Int*) = table.recordsFor(distances, 16, Wan, random)
    val answers = List.fill(10)(answer(255, 256, 255))
    answers.foreach { records =>
      records.take(5).toSet shouldBe near.flatMap(_.record).toSet
      records.size shouldBe 16
    }
    answers.map(_.take(5)).distinct.size should be > 1
    answers.map(_.drop(5).toSet).distinct.size should be > 1
    answer(256, 255).toSet shouldBe far.toSet

  /** The steps of hive's `FindnodeResults`: five nodes at one address contact us, each is PINGed within 60 seconds, and
    * a sixth asks for all of their distances. One node of each of the ten tests before it may still be in the table,
    * but is gone.
    */
  it should "give all nodes that hive's FindnodeResults expects" in {
    (1 to 50).foreach { seed =>
      new Fixture(seed.toLong):
        def newNode(port: Int) = contact(idOf(BigInt(256, random)), "172.17.0.2", port)
        (1 to 10).foreach { n =>
          val gone = newNode(40000 + n)
          add(gone, inbound(gone))
        }
        val bystanders = (1 to 5).map(n => newNode(50000 + n))
        bystanders.foreach(b => add(b, inbound(b)))
        while table.nextDueAt.exists(_ < 60_000_000_000L) do
          now = math.max(now, table.nextDueAt.getOrElse(now))
          val (next, due) = table.takeDue(now, random)
          table = next
          due.foreach(c => check(c, answered = bystanders.contains(c)))
        val distances = bystanders.map(b => NodeId.logDistance(LocalId, b.id)).distinct
        val asker = InetAddress.getByName("172.17.0.2")
        withClue(s"seed $seed: ") {
          table.recordsFor(distances, 16, asker, random).toSet shouldBe bystanders.flatMap(_.record).toSet
        }
    }
  }

  it should "give local addresses to local askers only" in new Fixture:
    addLive(contact(idAt(256, 1), "192.168.1.1"))
    addLive(contact(idAt(256, 2), "127.0.0.1"))
    addLive(contact(idAt(256, 3), "5.6.7.8"))
    served(Set(256), Wan) shouldBe 1
    served(Set(256), Lan) shouldBe 2
    served(Set(256), Loopback) shouldBe 3

  it should "serve a record only if it names the checked address, and none the asker may not hear of" in new Fixture:
    val ip = InetAddress.getByName("5.6.7.8")
    val other = InetAddress.getByName("5.6.7.9")
    def ip6(host: String) = Keys.ip6 -> ByteVector.view(InetAddress.getByName(host).getAddress)
    def servedWith(record: Option[com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord]): Int =
      table = NodeTable.empty(LocalId)
      addLive(contact(idAt(256, 1), "5.6.7.8").copy(record = record))
      served(Set(256))
    servedWith(Some(recordAt(ip, 30303, 1))) shouldBe 1
    servedWith(None) shouldBe 0
    servedWith(Some(recordAt(other, 30303, 1))) shouldBe 0
    servedWith(Some(recordAt(ip, 30304, 1))) shouldBe 0
    servedWith(Some(recordAt(ip, 30303, 1, ip6("2a00:1::1")))) shouldBe 1
    // We have checked neither of these.
    servedWith(Some(recordAt(other, 30303, 1, ip6("2a00:1::1")))) shouldBe 0
    servedWith(Some(recordAt(ip, 30303, 1, ip6("fd00::1")))) shouldBe 0
    served(Set(256), Lan) shouldBe 1

  it should "serve the record of a node with two addresses that is checked at the IPv6 one" in new Fixture:
    val ip = InetAddress.getByName("2a00:1::1")
    val record = recordAt(InetAddress.getByName("5.6.7.8"), 30303, 1, Keys.ip6 -> ByteVector.view(ip.getAddress))
    val node = contact(idAt(256, 1), "2a00:1::1").copy(record = Some(record))
    add(node, inbound(node)) shouldBe Added.Entry
    check(node, answered = true)
    served(Set(256)) shouldBe 1
    // An address without a port counts too.
    val lan = Keys.ip -> ByteVector.view(Lan.getAddress)
    add(node.copy(record = Some(recordAt(ip, 30303, 2, lan)))) shouldBe Added.Updated
    served(Set(256)) shouldBe 0

  it should "give the closest nodes to start a lookup from" in new Fixture:
    val nodes = (1 to 40).map(n => contact(idOf(BigInt(256, random)), s"5.$n.1.1"))
    nodes.foreach(add(_))
    val target = idOf(BigInt(256, random))
    def distance(c: Contact) = BigInt(1, c.id.bytes.xor(target.bytes).toArray)
    table.closest(target, 16) shouldBe table.entries.map(_.contact).sortBy(distance).take(16).toList
