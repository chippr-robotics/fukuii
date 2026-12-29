package com.chipprbots.scalanet.discovery.ethereum.v5

import java.net.InetAddress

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

  private class Fixture(seed: Long = 1L):
    val random = new Random(seed)
    var table: NodeTable = NodeTable.empty(LocalId)
    var now = 0L

    def add(contact: Contact, source: Source = Source.Found): Added =
      val (next, added) = table.add(contact, source, now, random)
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

    def served(distances: Set[Int], asker: InetAddress = Wan, limit: Int = 1000): Int =
      table.recordsFor(distances, limit, asker, random).size

  /** The caps, counted here without the table's help. */
  private def checkCaps(table: NodeTable): Unit =
    table.buckets.size shouldBe 17
    def networks(slots: Vector[NodeTable.Slot], v6: Boolean, bytes: Int): Iterable[Int] =
      slots
        .map(_.contact.address.ip)
        .filter(ip => !ip.isLAN && (ip.getAddress.length == 16) == v6)
        .groupBy(ip => ByteVector(ip.getAddress.take(bytes)))
        .values
        .map(_.size)
    def checkNetworks(slots: Vector[NodeTable.Slot], limits: (Int, Int, Int, Int)): Unit =
      val (v4Narrow, v6Narrow, v6Wide, v6Provider) = limits
      networks(slots, v6 = false, bytes = 3).foreach(_ should be <= v4Narrow)
      networks(slots, v6 = true, bytes = 8).foreach(_ should be <= v6Narrow)
      networks(slots, v6 = true, bytes = 6).foreach(_ should be <= v6Wide)
      networks(slots, v6 = true, bytes = 3).foreach(_ should be <= v6Provider)
    table.buckets.foreach { bucket =>
      bucket.entries.size should be <= 16
      bucket.replacements.size should be <= 10
      if bucket.entries.size < 16 then bucket.replacements shouldBe empty
      checkNetworks(bucket.all, (2, 2, 4, 50))
    }
    val all = table.buckets.flatMap(_.all)
    checkNetworks(all, (10, 10, 20, 100))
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
          random.nextInt(6) match
            case 0 =>
              now += random.nextInt(2000) * 1_000_000L
              val (next, due) = table.takeDue(now, random)
              table = next
              due.foreach(check(_, answered = random.nextBoolean()))
            case 1 => add(someone, Source.Inbound)
            case _ => add(someone)
          if step % 20 == 0 then withClue(s"seed $seed, step $step: ")(checkCaps(table))
        }
        withClue(s"seed $seed: ")(table.size should be > 30)
    }
  }

  it should "not let a flood from one network push out live nodes, or take more than its part" in {
    // Networks as the flood may choose them; the last one has a whole provider's IPv6 block.
    val floods = List[(Int, Random => String)](
      10 -> (r => s"6.6.6.${1 + r.nextInt(254)}"),
      10 -> (r => s"2a06:6:6:6::${1 + r.nextInt(9999)}"),
      20 -> (r => s"2a06:6:6:${1 + r.nextInt(9999)}::1"),
      100 -> (r => s"2a06:6:${1 + r.nextInt(9999)}::1")
    )
    floods.zipWithIndex.foreach { case ((most, host), i) =>
      new Fixture(i.toLong):
        val honest = fillBucket(256) ++ fillBucket(255) :+ contact(idAt(254, 1), "7.7.7.7")
        addLive(honest.last)
        (1 to 5000).foreach { n =>
          val source = if random.nextBoolean() then Source.Found else Source.Inbound
          add(contact(idAt(256 - random.nextInt(30), 1000 + n), host(random), seq = n.toLong), source)
        }
        honest.foreach(c => table.contains(c.id) shouldBe true)
        table.liveCount shouldBe honest.size
        val attackers = table.buckets.flatMap(_.all).filterNot(s => honest.exists(_.id == s.contact.id))
        withClue(s"flood $i: ")(attackers.size shouldBe most)
        checkCaps(table)
    }
  }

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
    add(contact(node, "5.6.7.8", seq = 5).copy(record = None), Source.Inbound) shouldBe Added.Unchanged
    served(Set(256)) shouldBe 1

    add(contact(node, "5.6.7.8", seq = 6)) shouldBe Added.Updated
    served(Set(256)) shouldBe 1 // the same address, which is checked
    add(contact(node, "5.6.7.9", seq = -1)) shouldBe Added.Updated // an unsigned number, the highest there is
    served(Set(256)) shouldBe 0
    add(contact(node, "5.6.7.10", seq = 1), Source.Inbound) shouldBe Added.Updated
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

  it should "give local addresses to local askers only" in new Fixture:
    addLive(contact(idAt(256, 1), "192.168.1.1"))
    addLive(contact(idAt(256, 2), "127.0.0.1"))
    addLive(contact(idAt(256, 3), "5.6.7.8"))
    served(Set(256), Wan) shouldBe 1
    served(Set(256), Lan) shouldBe 2
    served(Set(256), Loopback) shouldBe 3

  it should "serve a record only if it names the checked address and no other" in new Fixture:
    val ip = InetAddress.getByName("5.6.7.8")
    val other = InetAddress.getByName("5.6.7.9")
    val ip6 = Keys.ip6 -> ByteVector.view(InetAddress.getByName("2a00:1::1").getAddress)
    def servedWith(record: Option[com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord]): Int =
      table = NodeTable.empty(LocalId)
      addLive(contact(idAt(256, 1), "5.6.7.8").copy(record = record))
      served(Set(256))
    servedWith(Some(recordAt(ip, 30303, 1))) shouldBe 1
    servedWith(None) shouldBe 0
    servedWith(Some(recordAt(other, 30303, 1))) shouldBe 0
    servedWith(Some(recordAt(ip, 30304, 1))) shouldBe 0
    servedWith(Some(recordAt(ip, 30303, 1, ip6))) shouldBe 0

  it should "give the closest nodes to start a lookup from" in new Fixture:
    val nodes = (1 to 40).map(n => contact(idOf(BigInt(256, random)), s"5.$n.1.1"))
    nodes.foreach(add(_))
    val target = idOf(BigInt(256, random))
    def distance(c: Contact) = BigInt(1, c.id.bytes.xor(target.bytes).toArray)
    table.closest(target, 16) shouldBe table.entries.map(_.contact).sortBy(distance).take(16).toList
