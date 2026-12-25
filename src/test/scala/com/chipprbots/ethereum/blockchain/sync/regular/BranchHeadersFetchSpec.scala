package com.chipprbots.ethereum.blockchain.sync.regular

import java.net.InetSocketAddress

import org.apache.pekko.actor.testkit.typed.FishingOutcome
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.util.ByteString

import cats.effect.IO

import scala.concurrent.Await
import scala.concurrent.Promise
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent.MessageFromPeer
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.MessageClassifier
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.BlockHeaders
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetBlockHeaders
import com.chipprbots.ethereum.testing.Tags.*

/** The fetch of a refused branch's headers for the escalation (B-300 g; forge): it ends on an answer with none, once
  * the headers outweigh the head, or at the most it is to fetch, and never on an answer with fewer than were asked.
  */
class BranchHeadersFetchSpec extends ScalaTestWithActorTestKit with AnyFlatSpecLike with Matchers:

  private val commonBlock: BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(10))

  /** `count` headers of a branch on the common block, of difficulty 100 each. */
  private def branch(count: Int): Vector[BlockHeader] =
    (1 to count).foldLeft(Vector.empty[BlockHeader]) { (made, i) =>
      val parent = made.lastOption.getOrElse(commonBlock)
      made :+ commonBlock.copy(
        parentHash = parent.hash,
        number = BlockNumber(commonBlock.number.value + i),
        difficulty = Difficulty(100),
        extraData = ByteString(s"of the branch $i")
      )
    }

  private class Rig(
      wanted: Int,
      perRequest: Int,
      headWeight: Option[BigInt] = None,
      progress: BranchHeadersFetch.Progress = BranchHeadersFetch.Progress(),
      pace: Option[BranchHeadersFetch.Pace] = None
  ):
    val peer: Peer = Peer(
      PeerId("branch-peer"),
      new InetSocketAddress("127.0.0.1", 0),
      testKit.createTestProbe[PeerActor.Command]().ref,
      incomingConnection = false
    )
    val networkPeerManager: TestProbe[NetworkPeerManagerActor.Command] =
      testKit.createTestProbe[NetworkPeerManagerActor.Command]()
    val peerEventBus: TestProbe[PeerEventBusActor.Command] = testKit.createTestProbe[PeerEventBusActor.Command]()
    val told: Promise[List[BlockHeader]] = Promise()
    // the common block weighs 1000; the branch outweighs the head when its weight above that is more than the head's
    private def outweighs(headers: List[BlockHeader]): Boolean =
      headWeight.exists { head =>
        headers.foldLeft(ChainWeight.totalDifficultyOnly(1000))(_.increase(_)) > ChainWeight.totalDifficultyOnly(head)
      }
    val fetch: TypedActorRef[BranchHeadersFetch.Command] = testKit.spawn(
      BranchHeadersFetch(
        peer,
        commonBlock,
        wanted,
        perRequest,
        5.seconds,
        networkPeerManager.ref,
        peerEventBus.ref,
        outweighs,
        headers => IO(told.success(headers)).void,
        progress,
        pace
      )
    )

    /** The next request, answered with `headers`: the request. */
    def answer(headers: Seq[BlockHeader]): GetBlockHeaders =
      val request = networkPeerManager
        .expectMessageType[NetworkPeerManagerActor.SendMessageCmd]
        .message
        .underlyingMsg
        .asInstanceOf[GetBlockHeaders]
      val answerTo: TypedActorRef[PeerEvent] = peerEventBus.fishForMessage(3.seconds) {
        case SubscribeCmd(MessageClassifier(codes, _), _) if codes.contains(Codes.BlockHeadersCode) =>
          FishingOutcome.Complete
        case _ => FishingOutcome.ContinueAndIgnore
      } match
        case Seq(SubscribeCmd(_, subscriber)) => subscriber
        case other                            => fail(s"no subscription for the answer: $other")
      answerTo ! MessageFromPeer(BlockHeaders(request.requestId, headers), peer.id)
      request

    def toldHeaders(): List[BlockHeader] = Await.result(told.future, 5.seconds)

    def stopped(): Unit = testKit.createTestProbe[Any]().expectTerminated(fetch, 5.seconds)

  "The fetch of a branch's headers" should "go on after an answer with fewer headers than were asked for" taggedAs UnitTest in {
    val rig = new Rig(wanted = 20, perRequest = 4)
    val headers = branch(6)
    rig.answer(headers.take(1)).maxHeaders shouldBe BigInt(4)
    // a peer's limit, not the branch's end: the next are asked for
    val second = rig.answer(headers.slice(1, 5))
    second.block shouldBe Left(BigInt(12))
    rig.answer(headers.slice(5, 6)).block shouldBe Left(BigInt(16))
    // an answer with none ends it, and what was fetched is told
    rig.answer(Nil).block shouldBe Left(BigInt(17))
    rig.toldHeaders() shouldBe headers.toList
    rig.stopped()
  }

  it should "stop once the headers fetched outweigh the head" taggedAs UnitTest in {
    // 1000 + 2 x 100 is not more than 1250; 1000 + 4 x 100 is
    val rig = new Rig(wanted = 100, perRequest = 2, headWeight = Some(1250))
    val headers = branch(10)
    rig.answer(headers.take(2))
    rig.answer(headers.slice(2, 4))
    rig.toldHeaders() shouldBe headers.take(4).toList
    rig.networkPeerManager.expectNoMessage(300.millis)
    rig.stopped()
  }

  it should "stop at the most it is to fetch, and ask for no more than that" taggedAs UnitTest in {
    val rig = new Rig(wanted = 5, perRequest = 2)
    val headers = branch(10)
    rig.answer(headers.take(2))
    rig.answer(headers.slice(2, 4))
    rig.answer(headers.slice(4, 5)).maxHeaders shouldBe BigInt(1)
    rig.toldHeaders() shouldBe headers.take(5).toList
    rig.networkPeerManager.expectNoMessage(300.millis)
    rig.stopped()
  }

  it should "tell nothing for an answer that is not the branch's next headers, nor for a first answer with none" taggedAs UnitTest in {
    val unlinked = new Rig(wanted = 20, perRequest = 2)
    val headers = branch(6)
    unlinked.answer(headers.take(2))
    unlinked.answer(headers.slice(3, 5))
    unlinked.stopped()
    unlinked.told.isCompleted shouldBe false

    val none = new Rig(wanted = 20, perRequest = 2)
    none.answer(Nil)
    none.stopped()
    none.told.isCompleted shouldBe false
  }

  // each rule of a link on its own: a header that is the next by number but not the child of the one before, and one
  // that names the one before but is not the next by number
  it should "tell nothing for a header of the next number whose parent is not the header before it" taggedAs UnitTest in {
    val rig = new Rig(wanted = 2, perRequest = 2)
    val first = branch(1).head
    val notItsChild = first.copy(
      parentHash = commonBlock.hash,
      number = BlockNumber(first.number.value + 1),
      extraData = ByteString("of another branch")
    )
    rig.answer(Seq(first, notItsChild))
    rig.stopped()
    rig.told.isCompleted shouldBe false
  }

  it should "tell nothing for a header that names the header before it as its parent, at another number" taggedAs UnitTest in {
    val rig = new Rig(wanted = 2, perRequest = 2)
    val first = branch(1).head
    val skipping = first.copy(
      parentHash = first.hash,
      number = BlockNumber(first.number.value + 2),
      extraData = ByteString("a number skipped")
    )
    rig.answer(Seq(first, skipping))
    rig.stopped()
    rig.told.isCompleted shouldBe false
  }

  // herald H2 (#2497): what a peer can make of the one fetch there is
  it should "take no more of an answer than was asked for" taggedAs UnitTest in {
    val rig = new Rig(wanted = 5, perRequest = 3)
    val headers = branch(50)
    rig.answer(headers.take(40))
    rig.answer(headers.slice(3, 50)).block shouldBe Left(BigInt(14))
    rig.toldHeaders() shouldBe headers.take(5).toList
    rig.stopped()
  }

  it should "give up a peer that falls behind the least pace, tell nothing, and keep what it gave" taggedAs UnitTest in {
    val kept = new java.util.concurrent.atomic.AtomicReference(Vector.empty[BlockHeader])
    val rig = new Rig(
      wanted = 100,
      perRequest = 10,
      progress = BranchHeadersFetch.Progress(keep = kept.set(_)),
      pace = Some(BranchHeadersFetch.Pace(500.millis, perSecond = 20))
    )
    val headers = branch(10)
    // one header buys 50 ms; the next request is not answered, and its own time to answer is 5 s
    rig.answer(headers.take(1))
    val from = System.nanoTime()
    rig.stopped()
    (System.nanoTime() - from).nanos should be < 4.seconds
    rig.told.isCompleted shouldBe false
    kept.get shouldBe headers.take(1)
  }

  it should "allow the grace and the time its headers take at the least pace" taggedAs UnitTest in {
    val pace = BranchHeadersFetch.Pace(270.seconds, BranchHeadersFetch.HeadersPerSecond)
    pace.allows(0) shouldBe 270.seconds
    // the whole of a branch that is followed: under 12 minutes
    pace.allows(BlockImporter.MaxBranchHeadersFetched).toSeconds shouldBe 679
  }

  it should "go on from the headers kept, with a peer that has the last of them" taggedAs UnitTest in {
    val headers = branch(8)
    val rig = new Rig(wanted = 100, perRequest = 3, progress = BranchHeadersFetch.Progress(from = headers.take(5)))
    // block 15, the last one kept, is asked for with what follows it
    rig.answer(headers.slice(4, 7)).block shouldBe Left(BigInt(15))
    rig.answer(headers.slice(7, 8)).block shouldBe Left(BigInt(18))
    rig.answer(Nil)
    rig.toldHeaders() shouldBe headers.toList
    rig.stopped()
  }

  it should "start from the common block with a peer that is on another branch than the headers kept" taggedAs UnitTest in {
    val headers = branch(4)
    val another = branch(5).map(header => header.copy(extraData = ByteString("another")))
    val rig = new Rig(wanted = 100, perRequest = 10, progress = BranchHeadersFetch.Progress(from = another))
    rig.answer(headers.slice(4, 5)).block shouldBe Left(BigInt(15))
    rig.answer(headers).block shouldBe Left(BigInt(11))
    rig.answer(Nil)
    rig.toldHeaders() shouldBe headers.toList
    rig.stopped()
  }

  it should "ask for no more of a branch that is not judged again now, nor of one with a header against the rules" taggedAs UnitTest in {
    val headers = branch(6)
    val refused = new Rig(
      wanted = 100,
      perRequest = 2,
      progress = BranchHeadersFetch.Progress(notJudgedAgain =
        first => Option.when(first.hash == headers.head.hash)("refused a moment ago")
      )
    )
    refused.answer(headers.take(2))
    refused.stopped()
    refused.told.isCompleted shouldBe false

    val invalid = new java.util.concurrent.atomic.AtomicReference(Vector.empty[String])
    val against = new Rig(
      wanted = 100,
      perRequest = 2,
      progress = BranchHeadersFetch.Progress(
        againstTheRules = (below, next) => Option.when(below.hash == headers(1).hash)(s"${next.size} on block 12"),
        invalid = why => invalid.updateAndGet(_ :+ why): Unit
      )
    )
    against.answer(headers.take(2))
    against.answer(headers.slice(2, 4))
    against.stopped()
    against.told.isCompleted shouldBe false
    invalid.get shouldBe Vector("2 on block 12")
  }

  // forge, herald (#2497): headers no one mined are not to hold the fetch
  it should "check the seal of the first header, and of one of each answer, and end at one that is not valid" taggedAs UnitTest in {
    val headers = branch(12)
    val checked = new java.util.concurrent.atomic.AtomicReference(Vector.empty[BlockHeader])
    val invalid = new java.util.concurrent.atomic.AtomicReference(Vector.empty[String])
    val kept = new java.util.concurrent.atomic.AtomicReference(Vector.empty[BlockHeader])
    val ends = new java.util.concurrent.atomic.AtomicReference(Vector.empty[BranchHeadersFetch.End])
    def progress(unsealed: BlockHeader): BranchHeadersFetch.Progress = BranchHeadersFetch.Progress(
      keep = kept.set(_),
      invalid = why => invalid.updateAndGet(_ :+ why): Unit,
      unsealed = header =>
        checked.updateAndGet(_ :+ header): Unit
        Option.when(header == unsealed)(s"no seal at ${header.number.value}")
      ,
      ended = (end, _, _) => ends.updateAndGet(_ :+ end): Unit,
      pick = _ - 1
    )
    // made up from the first: one seal, and nothing more is asked for
    val madeUp = new Rig(wanted = 100, perRequest = 4, progress = progress(headers.head))
    madeUp.answer(headers.take(4))
    madeUp.stopped()
    madeUp.told.isCompleted shouldBe false
    checked.get shouldBe headers.take(1)
    invalid.get shouldBe Vector("no seal at 11")
    kept.get shouldBe empty
    // made up from the third answer on
    checked.set(Vector.empty)
    val later = new Rig(wanted = 100, perRequest = 4, progress = progress(headers(11)))
    later.answer(headers.take(4))
    later.answer(headers.slice(4, 8))
    later.answer(headers.slice(8, 12))
    later.stopped()
    later.told.isCompleted shouldBe false
    checked.get shouldBe Vector(headers.head, headers(3), headers(7), headers(11))
    kept.get shouldBe headers.take(8)
    ends.get shouldBe Vector(BranchHeadersFetch.End.Invalid, BranchHeadersFetch.End.Invalid)
  }

  // herald (#2497): what the shared generator gives is sent to peers elsewhere, and its state follows from it
  it should "take the header whose seal is checked from no generator a peer can foresee" taggedAs UnitTest in {
    def picks(): Seq[Int] =
      scala.util.Random.setSeed(1L)
      Seq.fill(4)(BranchHeadersFetch.Progress().pick(1 << 30))
    picks() should not be picks()
  }

  it should "not count the time a seal takes against the peer" taggedAs UnitTest in {
    val headers = branch(2)
    val slow = new java.util.concurrent.CountDownLatch(1)
    val rig = new Rig(
      wanted = 100,
      perRequest = 2,
      progress = BranchHeadersFetch.Progress(unsealed = _ =>
        slow.await(); None
      ),
      pace = Some(BranchHeadersFetch.Pace(1500.millis, perSecond = 20))
    )
    rig.answer(headers)
    // longer than the peer has
    testKit.createTestProbe[Any]().expectNoMessage(2.seconds)
    slow.countDown()
    rig.answer(Nil).block shouldBe Left(BigInt(13))
    rig.toldHeaders() shouldBe headers.toList
    rig.stopped()
  }

  it should "end where the headers are not on their way to outweigh the head, and say how it ended and what it held" taggedAs UnitTest in {
    val headers = branch(10)
    val ends = new java.util.concurrent.atomic.AtomicReference(Vector.empty[(BranchHeadersFetch.End, Int)])
    def progress(most: Int): BranchHeadersFetch.Progress = BranchHeadersFetch.Progress(
      onTrack = _.size < most,
      ended = (end, all, held) =>
        held should be > Duration.Zero
        ends.updateAndGet(_ :+ (end -> all.size)): Unit
    )
    val off = new Rig(wanted = 100, perRequest = 2, progress = progress(4))
    off.answer(headers.take(2))
    off.answer(headers.slice(2, 4))
    off.toldHeaders() shouldBe headers.take(4).toList
    off.networkPeerManager.expectNoMessage(300.millis)
    off.stopped()
    val most = new Rig(wanted = 2, perRequest = 2, progress = progress(100))
    most.answer(headers.take(2))
    most.stopped()
    val none = new Rig(wanted = 100, perRequest = 2, progress = progress(100))
    none.answer(headers.take(2))
    none.answer(Nil)
    none.stopped()
    val enough = new Rig(wanted = 100, perRequest = 2, headWeight = Some(1100), progress = progress(100))
    enough.answer(headers.take(2))
    enough.stopped()
    import BranchHeadersFetch.End
    ends.get shouldBe Vector(End.OffTrack -> 4, End.AtTheMost -> 2, End.NoMore -> 2, End.Enough -> 2)
  }

  "The peers passed over for a deep branch" should "be asked again after a while, longer for one that held the fetch longer" taggedAs UnitTest in {
    var now = 0.seconds
    val peers = new BlockImporter.DeepBranchPeers(capacity = 2, () => now)
    def peer(name: String, key: Option[ByteString] = None): Peer = Peer(
      PeerId(name),
      new InetSocketAddress("127.0.0.1", 0),
      testKit.createTestProbe[PeerActor.Command]().ref,
      incomingConnection = false,
      nodeId = key
    )
    val (a, b) = (peer("a"), peer("b", Some(ByteString("node b"))))
    peers.passedOver(a) shouldBe None
    peers.passOver(a, held = 1.second, least = 15.minutes)
    peers.passedOver(a) shouldBe Some(15.minutes)
    peers.passOver(b, held = 10.minutes, least = 15.minutes)
    peers.passedOver(b) shouldBe Some(20.minutes)
    peers.passOver(b, held = 40.minutes, least = 1.minute)
    peers.passedOver(b) shouldBe Some(30.minutes)
    now = 15.minutes
    peers.passedOver(a) shouldBe None
    // twice 40 minutes, and 30 at most
    peers.passedOver(b) shouldBe Some(15.minutes)
    // the same node on another connection
    peers.passedOver(peer("b again", b.nodeId)) shouldBe Some(15.minutes)
    // a few are remembered, the one passed over longest ago dropped first
    peers.passOver(a, 1.second, 15.minutes)
    peers.passOver(peer("c"), 1.second, 15.minutes)
    peers.passedOver(b) shouldBe None
    peers.passedOver(a) should not be empty
  }

  "The tries of deep branches" should "be counted for each, whichever is met in between, and be given back" taggedAs UnitTest in {
    val Seq(a, b) = branch(2).map(_.hash): @unchecked
    val tries = new BlockImporter.DeepBranchTries
    // met in turn: neither makes the other forgotten (herald H4)
    (1 to BlockImporter.DeepBranchFetches).foreach { _ =>
      tries.begin(a) shouldBe None
      tries.begin(b) shouldBe None
    }
    tries.usedUp(a) shouldBe true
    tries.begin(a).get should include("asked for 3 times")
    // the head had moved: that try was none (forge F2)
    tries.forgive(b)
    tries.begin(b) shouldBe None
    tries.refuse(b, "too long")
    tries.begin(b) shouldBe Some("too long")
  }

  it should "be remembered for a few branches, and hold off another look at one for a while" taggedAs UnitTest in {
    val hashes = branch(5).map(_.hash)
    var now = 0.seconds
    val tries = new BlockImporter.DeepBranchTries(capacity = 4, () => now)
    hashes.take(4).foreach(tries.refuse(_, "too long"))
    // the one met longest ago is dropped
    tries.begin(hashes(0)) shouldBe Some("too long")
    tries.refuse(hashes(4), "too long")
    tries.begin(hashes(0)) shouldBe Some("too long")
    tries.begin(hashes(1)) shouldBe None

    tries.notJudgedAgain(hashes(0)) shouldBe None
    tries.told(hashes(0))
    tries.notJudgedAgain(hashes(0)).get should include("too long")
    // the head outweighs what the escalation was told of: a wait at it is over, and it may have grown
    tries.told(hashes(0), Some(BigInt(1000)))
    tries.notJudgedAgain(hashes(0), Some(BigInt(999))) should not be empty
    tries.notJudgedAgain(hashes(0), Some(BigInt(1000))) shouldBe None
    now = BlockImporter.ToldAgainAfter
    tries.notJudgedAgain(hashes(0)) shouldBe None
  }

  "The headers kept of a branch" should "be those above one common block, with how many of them were found valid" taggedAs UnitTest in {
    val headers = branch(6)
    val another = headers.map(header => header.copy(extraData = ByteString("another")))
    val kept = new BlockImporter.BranchHeadersKept(limit = 5)
    kept.keep(commonBlock.hash, headers.take(3))
    kept.foundValid(headers.take(3).toList)
    kept.from(headers.head.hash) shouldBe Vector.empty
    kept.keep(commonBlock.hash, headers)
    kept.from(commonBlock.hash) shouldBe headers.take(5)
    kept.validOf(headers.toList) shouldBe 3
    kept.validOf(another.toList) shouldBe 0
    // another branch in their place: nothing of it was found valid
    kept.keep(commonBlock.hash, another)
    kept.validOf(headers.toList) shouldBe 0
    kept.validOf(another.toList) shouldBe 0
    kept.forget()
    kept.from(commonBlock.hash) shouldBe Vector.empty
  }

  "The refusals of a branch not taken beyond the fetch" should "be counted in a row at the same block, and again at another" taggedAs UnitTest in {
    val refusals = new BlockImporter.BeyondTheFetchRefusals
    (1 to 3).map(_ => refusals.record(14)) shouldBe Seq(1, 2, 3)
    refusals.record(15) shouldBe 1
    refusals.record(14) shouldBe 1
    BlockImporter.BeyondTheFetchRepeatsWarnAt shouldBe 3
  }
