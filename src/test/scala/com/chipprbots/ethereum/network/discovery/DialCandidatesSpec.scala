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

  private def found(id: Int, seq: Option[Long] = None, port: Int = 30303): Found =
    val bytes = ByteString(java.nio.ByteBuffer.allocate(64).putInt(id).array)
    Found(Node(bytes, InetAddress.getByName("5.6.7.8"), port, port), seq, mayBeDialled = true)

  private def test[A](capacity: Int)(f: DialCandidates => IO[A]): A =
    TestControl.executeEmbed(DialCandidates(capacity).flatMap(f)).unsafeRunSync()

  /** What is there to take, without waiting. */
  private def takeAll(candidates: DialCandidates): IO[List[Node]] =
    candidates.take.map(Option(_)).timeoutTo(1.second, IO.none).flatMap {
      case None       => IO.pure(Nil)
      case Some(node) => takeAll(candidates).map(node :: _)
    }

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

  it should "remember the addresses of a bounded number of nodes" taggedAs (UnitTest, NetworkTest) in {
    val start = DialCandidates.State(Map.empty)
    val state = (1 to DialCandidates.MaxRemembered + 10).foldLeft(start)((s, n) => s.learn(found(n)))
    state.best should have size DialCandidates.MaxRemembered.toLong
    state.best.keySet should not contain found(1).node.id
    state.best.keySet should contain(found(DialCandidates.MaxRemembered + 10).node.id)
  }
