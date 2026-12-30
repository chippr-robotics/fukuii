package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.network.discovery.DialFilter.Protocol
import com.chipprbots.ethereum.network.discovery.DialFilter.Protocol.*
import com.chipprbots.ethereum.network.discovery.NodeSource.Found
import com.chipprbots.ethereum.testing.Tags.*

class DialCandidatesSpec extends AnyFlatSpec with Matchers:

  private def idOf(id: Int): ByteString = ByteString(java.nio.ByteBuffer.allocate(64).putInt(id).array)

  private def foundAt(id: Int, host: String, seq: Option[Long] = None, port: Int = 30303): Found =
    Found(Node(idOf(id), InetAddress.getByName(host), port, port), seq, mayBeDialled = true)

  /** Each in a network of its own. */
  private def found(id: Int, seq: Option[Long] = None, port: Int = 30303): Found =
    foundAt(id, s"${20 + id / 62500}.${id / 250 % 250}.${id % 250}.1", seq, port)

  private def test[A](capacity: Int)(f: DialCandidates => IO[A]): A =
    TestControl.executeEmbed(DialCandidates(capacity).flatMap(f)).unsafeRunSync()

  /** What is there to take, without waiting. */
  private def takeAll(candidates: DialCandidates): IO[List[Node]] =
    candidates.take.map(Option(_)).timeoutTo(1.second, IO.none).flatMap {
      case None       => IO.pure(Nil)
      case Some(node) => takeAll(candidates).map(node :: _)
    }

  /** How many of these it takes. */
  private def accepted(candidates: DialCandidates, protocol: Protocol, nodes: Seq[Found]): IO[Int] =
    nodes.toList.traverse(candidates.offer(protocol, _)).map(_.count(identity))

  private def offerAll(candidates: DialCandidates, protocol: Protocol, nodes: Found*): IO[Unit] =
    nodes.traverse_(candidates.offer(protocol, _))

  behavior.of("DialCandidates")

  it should "take from both protocols in turn, and from one alone if the other has nothing" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val taken = test(capacity = 8) { candidates =>
      offerAll(candidates, Discv4, (1 to 5).map(found(_))*) >>
        offerAll(candidates, Discv5, found(11), found(12)) >> takeAll(candidates)
    }
    taken shouldBe List(1, 11, 2, 12, 3, 4, 5).map(found(_).node)
  }

  it should "give out a node that both protocols found once, at the address in its newer record" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val (older, newer) = (found(1, Some(4L), port = 1111), found(1, Some(5L), port = 2222))
    for (first, second) <- List((older, newer), (newer, older)) do
      val taken = test(capacity = 8) { candidates =>
        for
          _ <- candidates.offer(Discv4, first) >> candidates.offer(Discv5, second)
          once <- takeAll(candidates)
          _ <- IO.sleep(DialCandidates.RetryAfter)
          // Found again later, by the protocol that only knows the old address: the dialler sees the same one again.
          _ <- candidates.offer(Discv4, older)
          again <- takeAll(candidates)
        yield (once, again)
      }
      taken shouldBe ((List(newer.node), List(newer.node)))
  }

  it should "compare sequence numbers without a sign, and prefer any record to none" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    found(1, Some(-1L)).isNewerThan(found(1, Some(Long.MaxValue))) shouldBe true
    found(1, Some(0L)).isNewerThan(found(1)) shouldBe true
    found(1).isNewerThan(found(1, Some(0L))) shouldBe false
    found(1, Some(3L)).isNewerThan(found(1, Some(3L))) shouldBe false
  }

  it should "make a full protocol wait without holding up the other, and lose nothing when a taker gives up" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val taken = test(capacity = 1) { candidates =>
      for
        gaveUp <- candidates.take.map(Option(_)).timeoutTo(1.second, IO.none)
        feeder <- offerAll(candidates, Discv4, found(1), found(2)).start
        _ <- IO.sleep(1.second)
        _ <- candidates.offer(Discv5, found(11)).timeout(1.second)
        full <- candidates.offer(Discv5, found(12)).as(false).timeoutTo(1.second, IO.pure(true))
        all <- takeAll(candidates)
        _ <- feeder.joinWithNever
      yield (gaveUp, full, all)
    }
    taken shouldBe ((None, true, List(found(1), found(11), found(2)).map(_.node)))
  }

  it should "keep what it knows if another sighting has the same sequence number" taggedAs (UnitTest, NetworkTest) in {
    val (first, second) = (found(1, Some(4L), port = 1111), found(1, Some(4L), port = 2222))
    Found.merge(first, second) shouldBe first
    Found.merge(found(1), found(1, port = 2222)) shouldBe found(1)
    test(capacity = 8) { candidates =>
      offerAll(candidates, Discv4, first) >> offerAll(candidates, Discv5, second) >> takeAll(candidates)
    } shouldBe List(first.node)
  }

  it should "not offer a node that was given out again for a minute, and only once while it waits" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    test(capacity = 8) { candidates =>
      for
        first <- List(Discv4, Discv4, Discv5).traverse(candidates.offer(_, found(1)))
        _ <- candidates.take
        soon <- List(Discv4, Discv5).traverse(candidates.offer(_, found(1)))
        _ <- IO.sleep(DialCandidates.RetryAfter)
        later <- candidates.offer(Discv5, found(1))
      yield (first, soon, later)
    } shouldBe ((List(true, false, false), List(false, false), true))
  }

  it should "take at most two nodes of one address and four of one network, however often it is emptied" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    def taken(host: Int => String, isConfigured: ByteString => Boolean = _ => false): Int =
      TestControl
        .executeEmbed(DialCandidates(capacity = 8, isConfigured).flatMap { candidates =>
          (1 to 100).toList.traverse { n =>
            // The protocols share the limits.
            val protocol = if n % 2 == 0 then Discv4 else Discv5
            candidates.offer(protocol, foundAt(n, host(n))).flatTap(candidates.take.whenA(_)) <* IO.sleep(1.second)
          }
        })
        .unsafeRunSync()
        .count(identity)
    taken(_ => "5.6.7.8") shouldBe 2
    taken(n => s"5.6.7.$n") shouldBe 4
    taken(n => s"2a01:4f8:1:1::$n") shouldBe 2
    taken(n => s"2a01:4f8:1:$n::1") shouldBe 4
    taken(n => s"2a01:4f8:$n::1") shouldBe 16
    taken(n => s"5.6.$n.8") shouldBe 100
    // Test networks are on one host, and our own settings count for more.
    taken(_ => "127.0.0.1") shouldBe 100
    taken(_ => "5.6.7.8", isConfigured = _ => true) shouldBe 100
  }

  it should "give an address its share again after half an hour" taggedAs (UnitTest, NetworkTest) in {
    val near = (1 to 6).map(foundAt(_, "5.6.7.8"))
    test(capacity = 8) { candidates =>
      for
        first <- accepted(candidates, Discv4, near.take(4))
        _ <- takeAll(candidates) >> IO.sleep(DialCandidates.AdmissionTime)
        second <- accepted(candidates, Discv4, near.drop(2))
      yield (first, second)
    } shouldBe ((2, 2))
  }

  it should "count a node right that comes into our settings later, or leaves them" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    var trusted = Set.empty[ByteString]
    def learn(state: DialCandidates.State, found: Found, at: Long = 0L) = state.learn(found, at)
    val hosts = (1 to 4).map(foundAt(_, "5.6.7.8"))
    val two = hosts.take(3).foldLeft(DialCandidates.State.empty(trusted(_)))((state, n) => learn(state, n)._1)
    two.known should have size 2
    trusted = Set(idOf(1), idOf(3))
    val (three, taken) = learn(two, hosts(2))
    taken shouldBe true
    // Seen at a new address: from now on it does not count.
    val moved = learn(three, foundAt(1, "5.6.7.8", seq = Some(9L), port = 1))._1
    trusted = Set.empty
    learn(moved, hosts(3))._2 shouldBe true
    // Whatever changed in the meantime, nothing is left of them in the end.
    trusted = Set(idOf(2))
    val later = learn(moved, foundAt(9, "127.0.0.1"), DialCandidates.AdmissionTime.toNanos)._1
    later.known.keySet shouldBe Set(idOf(9))
    later.tally.counts shouldBe empty
  }

  it should "not follow a node to an address that has its share" taggedAs (UnitTest, NetworkTest) in {
    test(capacity = 8) { candidates =>
      accepted(candidates, Discv4, List(foundAt(1, "5.6.7.8"), foundAt(2, "5.6.7.8"), foundAt(3, "9.9.9.9"))) >>
        candidates.offer(Discv4, foundAt(3, "5.6.7.8", seq = Some(9L))) >> takeAll(candidates)
    }.map(_.addr.getHostAddress) shouldBe List("5.6.7.8", "5.6.7.8", "9.9.9.9")
  }

  it should "let a lookup wait while its queue is full" taggedAs (UnitTest, NetworkTest) in {
    def hasRoom(candidates: DialCandidates) =
      candidates.awaitRoom(Discv4).as(true).timeoutTo(1.second, IO.pure(false))
    test(capacity = 1) { candidates =>
      for
        empty <- hasRoom(candidates)
        _ <- candidates.offer(Discv4, found(1))
        full <- hasRoom(candidates)
        _ <- candidates.take
        again <- hasRoom(candidates) >> candidates.offer(Discv4, found(2))
      yield (empty, full, again)
    } shouldBe ((true, false, true))
  }

  it should "stay small, whatever is offered and however often" taggedAs (UnitTest, NetworkTest) in {
    def checkSizes(state: DialCandidates.State, nodes: Int) =
      state.known should have size nodes.toLong
      // All that grows: compare what is there, not what a collection says of itself.
      state.order.iterator.size shouldBe nodes
      state.order.iterator.toSet shouldBe state.known.keySet
      state.tally.counts.size should be <= 2 * nodes
    val few = 5
    val often = (1 to 100_000).foldLeft(DialCandidates.State.empty()) { (state, n) =>
      val id = 1 + n % few
      // Half of them with a newer record at another address, in another network.
      val next = state.learn(
        if n % 2 == 0 then found(id)
        else foundAt(id, s"${20 + n / 65536 % 80}.${n / 256 % 256}.${n % 256}.1", Some(n.toLong)),
        0L
      )
      // On the way too, as a state that grows makes this slower and slower.
      if n % 1000 == 0 then checkSizes(next._1, few)
      next._1
    }
    checkSizes(often, few)

    val max = DialCandidates.MaxRemembered
    // All of them wait.
    def offerAt(state: DialCandidates.State, n: Int, at: Long): DialCandidates.State = state.learn(found(n), at) match
      case (learned, true) => learned.add(Discv4, idOf(n))
      case (same, false)   => same
    val many = (1 to max + 10).foldLeft(DialCandidates.State.empty())(offerAt(_, _, 0L))
    checkSizes(many, max)
    // Those that came first still count, and make room when their time is over.
    many.known.keySet should contain(idOf(1))
    many.known.keySet should not contain idOf(max + 10)
    val later = offerAt(many, max + 10, DialCandidates.AdmissionTime.toNanos)
    checkSizes(later, 1)
    later.known.keySet shouldBe Set(idOf(max + 10))
  }

  it should "drop a node that has waited for too long, and give its place to others" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    test(capacity = 2) { candidates =>
      for
        _ <- offerAll(candidates, Discv4, found(1), found(2))
        _ <- IO.sleep(DialCandidates.AdmissionTime)
        // Found again: it is new, and has to wait for room.
        again <- candidates.offer(Discv4, found(1)).start
        _ <- candidates.offer(Discv5, found(11))
        taken <- takeAll(candidates)
        _ <- again.joinWithNever
        // No room is lost.
        more <- accepted(candidates, Discv4, List(found(3), found(4))).timeout(1.second)
      yield (taken, more)
    } shouldBe ((List(11, 1).map(found(_).node), 2))
  }
