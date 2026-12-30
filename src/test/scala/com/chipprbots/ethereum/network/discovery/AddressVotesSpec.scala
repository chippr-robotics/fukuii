package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

class AddressVotesSpec extends AnyFlatSpec with Matchers:
  import AddressVotes.*

  private def at(host: String, port: Int = 30303): InetSocketAddress =
    new InetSocketAddress(InetAddress.getByName(host), port)

  private val Us = at("81.200.1.1")
  private val Other = at("81.200.2.2")

  private class Fixture:
    // Steady clocks may start below zero, and pass the largest number.
    val clock = new AtomicLong(Long.MaxValue - 10.minutes.toNanos)
    var own: Set[InetAddress] = Set.empty
    val votes = new AddressVotes(() => clock.get, isOwn = address => own(address))

    /** The node at `voter`, which we asked first, says this. */
    def add(voter: String, endpoint: InetSocketAddress): Unit =
      votes.add(InetAddress.getByName(voter), endpoint, isChosen = true)

    def advance(by: FiniteDuration): Unit = clock.set(clock.get + by.toNanos)

    /** The nodes of these networks, each in one of its own, say this. */
    def say(networks: Range, endpoint: InetSocketAddress): Unit =
      networks.foreach(n => add(s"82.1.$n.1", endpoint))

    def v4: Option[InetSocketAddress] = votes.winners().v4
    def v6: Option[InetSocketAddress] = votes.winners().v6

  behavior.of("AddressVotes")

  it should "need the votes of five networks" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.say(1 to 4, Us)
    f.v4 shouldBe None
    f.say(5 to 5, Us)
    f.v4 shouldBe Some(Us)
    f.v6 shouldBe None
  }

  it should "count a network once, with the last thing one of its nodes said" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.say(1 to 4, Us)
    (1 to 100).foreach(n => f.add(s"82.1.4.$n", Us))
    f.v4 shouldBe None
    f.add("82.1.4.200", Other)
    f.say(5 to 5, Us)
    f.v4 shouldBe None // four for us, one for the other
    f.say(6 to 6, Us)
    f.v4 shouldBe Some(Us)
  }

  it should "need three quarters of the votes" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.say(1 to 2, Other)
    f.say(3 to 7, Us)
    f.v4 shouldBe None // 5 of 7
    f.say(8 to 8, Us)
    f.v4 shouldBe Some(Us) // 6 of 8
  }

  it should "know no address if a router shows each node another port" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    (1 to 50).foreach(n => f.say(n to n, at("81.200.1.1", 40000 + n)))
    f.v4 shouldBe None
  }

  it should "take the port others see" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.say(1 to 5, at("81.200.1.1", 40000))
    f.v4 shouldBe Some(at("81.200.1.1", 40000))
  }

  it should "count IPv4 and IPv6 apart" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    val us6 = at("2a01:db8::1")
    f.say(1 to 5, us6) // over IPv4 nobody sees that
    f.v6 shouldBe None
    f.say(1 to 5, Us)
    (1 to 5).foreach(n => f.add(s"2a0$n:1::1", us6))
    f.votes.winners() shouldBe LocalEndpoints(Some(Us), Some(us6))
  }

  it should "hear no local node, and nothing about an address that is not public" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new Fixture
    (1 to 9).foreach(n => f.add(s"192.168.$n.1", Us))
    List("192.168.1.5", "10.0.0.1", "127.0.0.1", "0.0.0.0", "100.64.0.1").foreach(host => f.say(1 to 9, at(host)))
    f.say(1 to 9, at("81.200.1.1", 0))
    f.v4 shouldBe None
    // They have not taken a vote from anybody either.
    f.say(1 to 5, Us)
    f.v4 shouldBe Some(Us)
  }

  it should "forget a vote after its time" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.say(1 to 4, Us)
    f.advance(VoteLifetime)
    f.say(5 to 8, Us)
    f.v4 shouldBe None
    f.say(9 to 9, Us)
    f.v4 shouldBe Some(Us)
  }

  it should "keep the address when nobody says anything any more" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.say(1 to 5, Us)
    f.advance(1.day)
    f.v4 shouldBe Some(Us)
  }

  it should "change it only for one that stays ahead without a break" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.say(1 to 10, Us)
    f.say(1 to 10, Other)
    f.advance(ChangeAfter - 1.second)
    f.v4 shouldBe Some(Us)
    f.say(1 to 5, Us) // it is not ahead any more
    f.advance(1.second)
    f.v4 shouldBe Some(Us)
    f.say(1 to 10, Other)
    f.advance(ChangeAfter - 1.second)
    f.v4 shouldBe Some(Us)
    f.advance(1.second)
    f.v4 shouldBe Some(Other)
  }

  it should "drop it when all see another port each, but not at once" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    def sayManyPorts() = (1 to 5).foreach(n => f.say(n to n, at("81.200.1.1", 40000 + n)))
    f.say(1 to 5, Us)
    f.v4 shouldBe Some(Us)
    sayManyPorts()
    f.advance(ChangeAfter - 1.second)
    f.v4 shouldBe Some(Us)
    f.say(6 to 6, Us) // one still sees us there
    f.advance(1.second)
    f.v4 shouldBe Some(Us)
    f.advance(VoteLifetime) // and now nobody says anything
    f.v4 shouldBe Some(Us)
    sayManyPorts()
    f.v4 shouldBe Some(Us)
    f.advance(ChangeAfter)
    f.v4 shouldBe None
  }

  it should "not change it on a few votes" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.say(1 to 10, Us)
    f.advance(1.hour)
    (1 to 100).foreach { _ =>
      f.say(1 to 4, Other)
      f.advance(1.minute)
      f.v4 shouldBe Some(Us)
    }
  }

  it should "remember a limited number of networks, the latest" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.say(0 to 99, Other)
    f.advance(1.second)
    (0 until MaxNetworks).foreach(n => f.add(s"83.1.$n.1", Us))
    // The hundred older ones have made room.
    f.advance(ChangeAfter)
    f.v4 shouldBe Some(Us)
  }

  it should "give a node that contacted us first no vote" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    (1 to 50).foreach(n => f.votes.add(InetAddress.getByName(s"82.2.$n.1"), Other, isChosen = false))
    f.v4 shouldBe None
    // Nor does it count against the others.
    f.say(1 to 5, Us)
    f.v4 shouldBe Some(Us)
  }

  // ---- The local network --------------------------------------------------

  private def ip(host: String): InetAddress = InetAddress.getByName(host)

  "AddressVotes.onLan" should "be the address of this host that a local node sees" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.own = Set("172.18.0.3", "192.168.1.5", "fd00::5", "127.0.0.1", "fe80::1", "81.200.1.1").map(ip)
    // Not an address of ours, or not one for a local network.
    List("172.18.0.1", "127.0.0.1", "81.200.1.1").foreach(host => f.add("172.18.0.2", at(host)))
    f.add("fe80::2", at("fe80::1"))
    f.add("172.18.0.2", at("fd00::5"))
    f.votes.onLan() shouldBe empty
    // One word is enough, whoever was first.
    f.votes.add(ip("172.18.0.2"), at("172.18.0.3"), isChosen = false)
    f.votes.onLan() shouldBe List(ip("172.18.0.3"))
    // The first one stays while this host has it.
    f.add("192.168.1.9", at("192.168.1.5"))
    f.add("fd00::9", at("fd00::5"))
    f.votes.onLan().toSet shouldBe Set(ip("172.18.0.3"), ip("fd00::5"))
    f.own -= ip("172.18.0.3")
    f.votes.onLan() shouldBe List(ip("fd00::5"))
    f.add("192.168.1.9", at("192.168.1.5"))
    f.votes.onLan().toSet shouldBe Set(ip("192.168.1.5"), ip("fd00::5"))
    f.v4 shouldBe None
  }

  it should "be none once a public node has answered" taggedAs (UnitTest, NetworkTest) in {
    val f = new Fixture
    f.own = Set(ip("192.168.1.5"))
    f.add("192.168.1.9", at("192.168.1.5"))
    f.votes.onLan() should not be empty
    f.votes.add(ip("82.1.1.1"), at("81.200.1.1", 40000), isChosen = false)
    f.votes.onLan() shouldBe empty
  }

  // ---- A small network ----------------------------------------------------

  /** Mordor: 19 nodes that answer, of which some share a network or stand beside us. discv4 asks each of them when it
    * meets it, and again every 12 hours.
    */
  private class SmallNetwork extends Fixture:
    private val shared = List(1, 1, 1, 2, 2, 2, 3, 3, 4, 5, 6, 7, 8, 9)
    private val nodes = shared.zipWithIndex.map((network, n) => s"82.1.$network.${n + 1}") ++
      List.tabulate(5)(n => s"192.168.1.${n + 1}")

    /** All are asked within some minutes. */
    def round(seen: Int => InetSocketAddress): Unit =
      nodes.zipWithIndex.foreach { (node, n) =>
        add(node, seen(n))
        advance(10.seconds)
        v4
      }

    def wait(time: FiniteDuration): Unit =
      (1L to time.toSeconds / 15).foreach { _ =>
        advance(15.seconds)
        v4
      }

  "A small network" should "lead to our address in the first round" taggedAs (UnitTest, NetworkTest) in {
    val f = new SmallNetwork
    f.round(_ => Us)
    f.v4 shouldBe Some(Us)
  }

  it should "lead to a changed address in the round after the change" taggedAs (UnitTest, NetworkTest) in {
    val f = new SmallNetwork
    f.round(_ => Us)
    f.wait(12.hours)
    f.v4 shouldBe Some(Us)
    f.round(_ => Other)
    f.v4 shouldBe Some(Us)
    f.wait(ChangeAfter)
    f.v4 shouldBe Some(Other)
  }

  it should "lead to no address rather than to one that only the nodes of a few networks see" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val f = new SmallNetwork
    f.round(n => if n < 9 then Other else Us) // 9 nodes in 4 networks, 5 nodes in 5
    f.v4 shouldBe None
  }
