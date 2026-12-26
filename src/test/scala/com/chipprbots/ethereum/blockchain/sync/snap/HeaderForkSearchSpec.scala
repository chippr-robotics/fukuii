package com.chipprbots.ethereum.blockchain.sync.snap

import java.net.InetAddress
import java.net.InetSocketAddress

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.util.ByteString

import scala.annotation.tailrec

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.testing.Tags.*

/** Where the downloaded chain leaves the peers' (B-1231): the rounds of [[HeaderForkSearch]], without the download. */
class HeaderForkSearchSpec extends ScalaTestWithActorTestKit() with AnyFlatSpecLike with Matchers:

  import HeaderForkSearch.Step

  private def hash(chain: String, height: BigInt): BlockHash =
    BlockHash(ByteString(s"$chain-$height".padTo(32, ' ').take(32)))

  /** The stored chain: the peers' up to `fork`, then another. */
  private def stored(fork: BigInt)(height: BigInt): BlockHash =
    hash(if height <= fork then "real" else "forged", height)

  /** A voter's answer for a height: None when it has none. */
  private type Voter = BigInt => Option[BlockHash]
  private val honest: Voter = height => Some(hash("real", height))
  private def forger(fork: BigInt): Voter = height => Some(stored(fork)(height))
  private val silent: Voter = _ => None

  /** The outcome of a search at `tip`, and the heights asked for. */
  private def search(tip: BigInt, fork: BigInt, voters: Voter*): (Step, Vector[BigInt]) =
    val byId = voters.zipWithIndex.map { case (voter, i) => PeerId(s"voter-$i") -> voter }.toMap
    @tailrec
    def loop(round: HeaderForkSearch, asked: Vector[BigInt]): (Step, Vector[BigInt]) =
      val answered = byId.foldLeft(round) { case (r, (id, voter)) => r.sent(id).answered(id, voter(r.at)) }
      answered.roundOver shouldBe true
      answered.settle match
        case Step.Ask(next, height) =>
          loop(next.round(height, stored(fork)(height), byId.keySet.filter(next.mayVote(_, height))), asked :+ round.at)
        case outcome => (outcome, asked :+ round.at)
    loop(HeaderForkSearch.begin(tip, stored(fork)(tip), byId.keySet), Vector.empty)

  "A fork search" should "find the last common block at any depth, in few rounds" taggedAs UnitTest in {
    val tip = BigInt(24_000_000)
    for fork <- Seq[BigInt](tip - 1, tip - 16, tip - 17, tip - 20_000, 15_537_393, 1, 0) do
      val (outcome, asked) = search(tip, fork, honest, honest, forger(fork))
      outcome shouldBe Step.ForkAt(fork, exact = true)
      asked.head shouldBe tip
      asked.size should be <= 34
  }

  it should "find it near genesis too" taggedAs UnitTest in {
    for
      tip <- 1 to 40
      fork <- 0 until tip
    do search(tip, fork, honest)._1 shouldBe Step.ForkAt(fork, exact = true)
  }

  it should "keep a chain most peers hold, after one round" taggedAs UnitTest in {
    search(1000, 1000, honest, honest, forger(990)) shouldBe (Step.Kept(byMajority = true), Vector(BigInt(1000)))
  }

  it should "keep the stored chain on a tie, and say so" taggedAs UnitTest in {
    search(1000, 990, honest, forger(990))._1 shouldBe Step.Kept(byMajority = false)
  }

  it should "take the only peer's answer" taggedAs UnitTest in {
    search(1000, 990, honest)._1 shouldBe Step.ForkAt(990, exact = true)
  }

  it should "go on without the peers that hold no header there" taggedAs UnitTest in {
    val (outcome, asked) = search(1000, 990, honest, silent, silent)
    outcome shouldBe Step.ForkAt(990, exact = true)
    asked.take(3) shouldBe Vector[BigInt](1000, 1000, 984) // asked again there, without them
    search(1000, 990, honest, honest, forger(990), silent, silent, silent, silent)._1 shouldBe
      Step.ForkAt(990, exact = true)
  }

  it should "end at a height not disputed when the peers stop answering on the way" taggedAs UnitTest in {
    // holds headers only below 900 and from 998 on
    val gap: Voter = height => if height >= 900 && height < 998 then None else honest(height)
    search(1000, 990, gap, gap)._1 shouldBe Step.ForkAt(872, exact = false) // asked lower, then given up above it
    val laterGap: Voter = height => if height > 984 && height < 1000 then None else honest(height)
    search(1000, 990, laterGap, laterGap)._1 shouldBe Step.ForkAt(984, exact = false)
  }

  it should "end with nothing when nobody holds any height below a disputed tip" taggedAs UnitTest in {
    val tipOnly: Voter = height => if height == 1000 then honest(height) else None
    search(1000, 990, tipOnly, tipOnly)._1 shouldBe Step.Undecided
  }

  it should "not ask about a tip known to be wrong" taggedAs UnitTest in {
    HeaderForkSearch.below(1000, hash("forged", 1000)) match
      case Step.Ask(_, height) => height shouldBe BigInt(984)
      case other               => fail(s"expected a round, got $other")
    HeaderForkSearch.below(1, hash("forged", 1)) shouldBe Step.ForkAt(0, exact = true)
  }

  it should "end a round once the missing votes cannot change it" taggedAs UnitTest in {
    val ids = (1 to 5).map(i => PeerId(s"p$i"))
    val begun = ids.foldLeft(HeaderForkSearch.begin(1000, hash("forged", 1000), ids.toSet))(_.sent(_))
    val two = ids.take(2).foldLeft(begun)(_.answered(_, honest(1000)))
    two.roundOver shouldBe false
    val three = two.answered(ids(2), honest(1000))
    three.roundOver shouldBe true // two are missing, and three hold another header
    // One vote for the stored header leaves it open again
    two.answered(ids(2), Some(hash("forged", 1000))).roundOver shouldBe false
  }

  it should "not settle a round that may still end in a tie" taggedAs UnitTest in {
    val (liar, peer) = (PeerId("liar"), PeerId("peer"))
    val begun = HeaderForkSearch.begin(1000, hash("forged", 1000), Set(liar, peer)).sent(liar).sent(peer)
    val first = begun.answered(liar, Some(hash("forged", 1000)))
    first.roundOver shouldBe false
    first.closed shouldBe first // half is not enough
    first.answered(peer, honest(1000)).settle shouldBe Step.Kept(byMajority = false)
  }

  it should "go lower on a tie when the tip is known to be wrong" taggedAs UnitTest in {
    HeaderForkSearch.below(1000, hash("forged", 1000)) match
      case Step.Ask(next, height) =>
        val ids = Set(PeerId("liar"), PeerId("peer"))
        val round = ids.foldLeft(next.round(height, hash("forged", height), ids))(_.sent(_))
        round
          .answered(PeerId("liar"), Some(hash("forged", height)))
          .answered(PeerId("peer"), honest(height))
          .settle match
          case Step.Ask(_, lower) => lower should be < height
          case other              => fail(s"expected a lower round, got $other")
      case other => fail(s"expected a round, got $other")
  }

  it should "close a round without its slow voters, only when more than half have answered" taggedAs UnitTest in {
    val ids = (1 to 4).map(i => PeerId(s"p$i"))
    val begun = ids.foldLeft(HeaderForkSearch.begin(1000, hash("forged", 1000), ids.toSet))(_.sent(_))
    val two = begun.answered(ids(0), honest(1000)).answered(ids(1), Some(hash("forged", 1000)))
    two.closed shouldBe two
    val closed = two.answered(ids(2), honest(1000)).closed
    closed.roundOver shouldBe true
    closed.mayVote(ids(3), 1000) shouldBe true // slow, not silent
  }

  it should "not add up votes for different headers" taggedAs UnitTest in {
    def alone(name: String): Voter = height => Some(hash(name, height))
    search(1000, 1000, honest, honest, alone("a"), alone("b"), alone("c"))._1 shouldBe Step.Kept(byMajority = true)
  }

  it should "decide nothing when nobody answers" taggedAs UnitTest in {
    search(1000, 990, silent, silent)._1 shouldBe Step.Undecided
  }

  it should "not wait for a voter whose request failed, nor ask one that is gone, nor count an answer twice" taggedAs
    UnitTest in {
      val (a, b, c) = (PeerId("a"), PeerId("b"), PeerId("c"))
      val begun = HeaderForkSearch.begin(10, hash("real", 10), Set(a, b, c)).sent(a).sent(b)
      begun.roundOver shouldBe false
      val after = begun.keeping(connected = _ != c, inFlight = _ == a)
      after.roundOver shouldBe false
      after.mayVote(b, 10) shouldBe true // one miss
      val answered = after.answered(a, Some(hash("x", 10))).answered(a, Some(hash("x", 10)))
      answered.roundOver shouldBe true
      answered.votes should have size 1
      answered.answered(b, Some(hash("x", 10))).votes should have size 1 // too late
      val again = answered.round(10, hash("real", 10), Set(a, b)).sent(b).keeping(_ => true, _ => false)
      again.mayVote(b, 10) shouldBe false
      again.mayVote(a, 10) shouldBe true
    }

  private def peerAt(id: String, address: String, incoming: Boolean = false): Peer =
    Peer(
      PeerId(id),
      new InetSocketAddress(InetAddress.getByName(address), 30303),
      createTestProbe[PeerActor.Command]().ref,
      incomingConnection = incoming
    )

  "The voters" should "be one peer of each public network, and each peer of a private one" taggedAs UnitTest in {
    val peers = Seq(
      peerAt("a", "52.1.2.3"),
      peerAt("b", "52.1.2.200"), // a's /24
      peerAt("c", "52.1.3.3"),
      peerAt("d", "2a01:4f8:c0c:1::1"),
      peerAt("e", "2a01:4f8:c0c:2::9"), // d's /48
      peerAt("f", "2a01:4f8:c0d::1"),
      peerAt("g", "10.0.0.1"),
      peerAt("h", "10.0.0.2"),
      peerAt("i", "127.0.0.1"),
      peerAt("j", "fd00::1"),
      peerAt("k", "fd00::2")
    )
    HeaderForkSearch.voters(peers).map(_.value) shouldBe Set("a", "c", "d", "f", "g", "h", "i", "j", "k")
  }

  they should "be one of all the peers that came in through a gateway, where others have public addresses" taggedAs
    UnitTest in {
      val gateway = (1 to 5).map(i => peerAt(s"g$i", "172.17.0.1", incoming = true))
      val public = Seq(peerAt("a", "52.1.2.3"), peerAt("b", "52.9.2.3"))
      HeaderForkSearch.voters(gateway ++ public).map(_.value) shouldBe Set("g1", "a", "b")
      HeaderForkSearch.voters(gateway) should have size 5
    }

  they should "be no more than the limit" taggedAs UnitTest in {
    val peers = (1 to 40).map(i => peerAt(s"p$i", s"52.1.$i.1"))
    HeaderForkSearch.voters(peers) should have size HeaderForkSearch.MaxVoters.toLong
  }
