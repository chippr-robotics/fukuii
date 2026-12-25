package com.chipprbots.ethereum.blockchain.sync.snap

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicLong

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.duration.*

import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.blockchain.sync.Blacklist
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistId
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistReason
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.consensus.pow.validators.PoWBlockHeaderValidator
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.PivotOnBranch
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerSelector
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.MessageClassifier
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.testing.Tags.*

/** The SNAP header download's window (B-522): several header ranges are asked for at once, each of another peer, and
  * stored in order. A response that arrives before the ranges below it is held and checked against its stored parent
  * when the cursor reaches it, exactly as a response to a single request is; the peer that served it answers for it.
  * Driven through the wire protocol with real mined Mordor headers from genesis.
  */
class ChainDownloaderHeaderWindowSpec
    extends ScalaTestWithActorTestKit()
    with AnyFlatSpecLike
    with Matchers
    with Eventually
    with TestSyncConfig:

  implicit private val classicSystem: org.apache.pekko.actor.ActorSystem = system.classicSystem

  // A response's validation includes an Ethash cache build on first use of an epoch (about a second).
  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = scaled(Span(15, Seconds)), interval = scaled(Span(50, Millis)))

  import PowHeaderFixtures.*

  private val genesis: BlockHeader = fromGenesis.head

  /** Validated as block import validates Mordor, seals sampled at a fixed position (the first of each 16). */
  private def mordorCheck: HeaderChainCheck =
    new HeaderChainCheck.Validated(PoWBlockHeaderValidator, mordorConfig, sealSampleWindow = 16, random = _ => 0)

  final private class RecordingBlacklist extends Blacklist:
    private val delegate = CacheBasedBlacklist.empty(100)
    @volatile var added: Vector[(BlacklistId, BlacklistReason)] = Vector.empty
    override def isBlacklisted(id: BlacklistId): Boolean = delegate.isBlacklisted(id)
    override def add(id: BlacklistId, duration: FiniteDuration, reason: BlacklistReason): Unit =
      added :+= (id -> reason)
      delegate.add(id, duration, reason)
    override def remove(id: BlacklistId): Unit = delegate.remove(id)
    override def keys: Set[BlacklistId] = delegate.keys

  /** A downloader with `peers` peers, `slots` requests at once and a window of `window` ranges, on a clock the test
    * moves (so the second request for the range above the cursor is sent only when a test says so).
    */
  final private class Rig(
      check: HeaderChainCheck,
      peers: Int,
      slots: Int,
      window: Int,
      target: BigInt = BigInt(256),
      perRequest: Int = 32,
      deferred: Boolean = true,
      prepare: AppStateStorage => Unit = _ => ()
  ):
    val storage: EphemBlockchainTestSetup = new EphemBlockchainTestSetup {}
    val appState: AppStateStorage = storage.storagesInstance.storages.appStateStorage
    val blacklist = new RecordingBlacklist
    val clock = new AtomicLong(1_763_300_000_000L)
    val networkPeerManager: TestProbe = TestProbe()
    val peerEventBus: TestProbe = TestProbe()
    val peerIds: Vector[PeerId] = Vector.tabulate(peers)(i => PeerId(s"window-peer-$i"))

    storage.blockchainWriter.save(
      Block(genesis, BlockBody.empty),
      Nil,
      ChainWeight.totalDifficultyOnly(genesis.difficulty.value),
      saveAsBestBlock = true
    )
    prepare(appState)

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit.spawn(
      ChainDownloader(
        blockchainReader = storage.blockchainReader,
        blockchainWriter = storage.blockchainWriter,
        appStateStorage = appState,
        networkPeerManager = networkPeerManager.ref,
        peerEventBus = peerEventBus.ref,
        syncConfig = defaultSyncConfig.copy(
          blockHeadersPerRequest = perRequest,
          blacklistDuration = 60.seconds,
          chainDownloadHeaderWindow = window,
          chainDownloadHeaderHedgeDelay = 2.seconds
        ),
        replyTo = TestProbe().ref,
        maxConcurrentRequests = slots,
        blacklist = blacklist,
        deferBodiesAndReceipts = deferred,
        headerChainCheck = check,
        nowMs = () => clock.get()
      ),
      s"chain-downloader-header-window-${System.nanoTime()}"
    )

    private def peer(id: PeerId): Peer =
      Peer(id, new InetSocketAddress("127.0.0.1", 0), TestProbe(id.value).ref, incomingConnection = false)
    private val status =
      RemoteStatus(Capability.ETH68, 63, ChainWeight.totalDifficultyOnly(1), ByteString("best"), genesis.hash.value)
    private val info = PeerInfo(status, status.chainWeight, forkAccepted = true, BigInt(10_000_000), status.bestHash)

    networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds).replyTo !
      NetworkPeerManagerActor.HandshakedPeers(peerIds.map(id => peer(id) -> info).toMap)
    networkPeerManager.ignoreMsg { case _: NetworkPeerManagerActor.GetHandshakedPeersCmd => true }

    downloader ! ChainDownloader.Start(target)
    dispatch()

    /** Run a dispatch now (the start timer waits 2 s). */
    def dispatch(): Unit = downloader ! ChainDownloader.BoostConcurrency(slots)

    final case class HeaderRequest(
        peerId: PeerId,
        requestId: BigInt,
        from: BigInt,
        max: BigInt,
        replyTo: TypedActorRef[PeerEvent]
    ):
      def answer(headers: Seq[BlockHeader]): Unit =
        replyTo ! PeerEvent.MessageFromPeer(ETHPackets.BlockHeaders(requestId, headers), peerId)

    // The request handlers' subscriptions for header replies, by peer, in the order they were made (a handler
    // subscribes before it sends, so a request's subscription is the oldest of its peer's not yet taken).
    private val subscriptions: mutable.Map[PeerId, mutable.Queue[TypedActorRef[PeerEvent]]] = mutable.Map.empty

    private def subscriptionOf(peerId: PeerId): TypedActorRef[PeerEvent] =
      def waiting = subscriptions.get(peerId).filter(_.nonEmpty)
      while waiting.isEmpty do
        peerEventBus.receiveOne(5.seconds) match
          case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(p)), ref)
              if codes.contains(Codes.BlockHeadersCode) =>
            subscriptions.getOrElseUpdate(p, mutable.Queue.empty).enqueue(ref)
          case null => fail(s"no header subscription for $peerId")
          case _    => ()
      waiting.get.dequeue()

    /** The header request the downloader sends within `wait`, if it sends one. */
    def requestWithin(wait: FiniteDuration): Option[HeaderRequest] =
      networkPeerManager.receiveOne(wait) match
        case send: NetworkPeerManagerActor.SendMessageCmd => Some(headerRequest(send))
        case null                                         => None
        case other                                        => fail(s"expected a header request, got $other")

    /** The next header request the downloader sends. */
    def nextRequest(): HeaderRequest =
      headerRequest(networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](15.seconds))

    private def headerRequest(send: NetworkPeerManagerActor.SendMessageCmd): HeaderRequest =
      send.message.underlyingMsg match
        case ETHPackets.GetBlockHeaders(id, Left(from), max, _, _) =>
          HeaderRequest(send.peerId, id, from, max, subscriptionOf(send.peerId))
        case other => fail(s"expected a header request, got $other")

    /** The next `n` header requests, lowest range first (each is sent by its own handler, in no fixed order). */
    def nextRequests(n: Int): Seq[HeaderRequest] = (1 to n).map(_ => nextRequest()).sortBy(_.from)

    def noRequest(): Unit = networkPeerManager.expectNoMessage(300.millis)

    /** The next message the downloader sends a peer, whatever it asks for. */
    def nextSend(): NetworkPeerManagerActor.SendMessageCmd =
      networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](15.seconds)

    def cursor: BigInt = appState.getBackfillBestHeader()
    def stored(number: BigInt): Option[BlockHeader] = storage.blockchainReader.getBlockHeaderByNumber(number)

  /** The run `from..from+max-1` of the fixture, with `edit` applied to the header at `at`. */
  private def run(from: BigInt, max: BigInt, at: Option[BigInt] = None, edit: BlockHeader => BlockHeader = identity) =
    fromGenesis.slice(from.toInt, (from + max).toInt).map(h => if at.contains(h.number.value) then edit(h) else h)

  private def run(request: Rig#HeaderRequest): Seq[BlockHeader] = run(request.from, request.max)

  /** Another chain for the blocks `from..from+max-1`: the fixture's, with another state root, the first naming `parent`
    * and each of the rest the one before it.
    */
  private def forkedFrom(parent: BlockHash, from: BigInt, max: BigInt): IndexedSeq[BlockHeader] =
    run(from, max)
      .foldLeft(Vector.empty[BlockHeader]) { (chain, header) =>
        chain :+ header.copy(parentHash = chain.lastOption.fold(parent)(_.hash), stateRoot = otherRoot)
      }

  private val elsewhere = BlockHash(ByteString(Array.fill(32)(0x5a.toByte)))
  private val otherRoot = TrieRoot(ByteString(Array.fill(32)(0x5a.toByte)))

  "ChainDownloader's header window" should "ask different peers for consecutive ranges and store them in order" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = new Rig(mordorCheck, peers = 4, slots = 4, window = 4)
    val requests = rig.nextRequests(4)
    requests.map(_.from) shouldBe Seq(1, 33, 65, 97).map(BigInt(_))
    requests.map(_.max).toSet shouldBe Set(BigInt(32))
    requests.map(_.peerId).toSet.size shouldBe 4
    rig.noRequest() // the window is full

    // the ranges above the first arrive before it: nothing is stored without its parent
    requests.drop(1).reverse.foreach(r => r.answer(run(r)))
    rig.noRequest() // held responses keep their place in the window
    rig.cursor shouldBe BigInt(0)
    rig.stored(33) shouldBe None

    // the first range arrives: all four are stored, in order, with the weights from genesis
    requests.head.answer(run(requests.head))
    eventually(rig.cursor shouldBe BigInt(128))
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(fromGenesis(128).hash.value)
    (1 to 128).foreach(n => rig.stored(n) shouldBe Some(fromGenesis(n)))
    rig.storage.blockchainReader.getChainWeightByHash(fromGenesis(128).hash).map(_.totalDifficulty.value) shouldBe
      Some(fromGenesis.take(129).map(_.difficulty.value).sum)
    rig.blacklist.added shouldBe empty

    // and the window moves on, to the target and no further
    val more = rig.nextRequests(4)
    more.map(_.from) shouldBe Seq(129, 161, 193, 225).map(BigInt(_))
    more.foreach(r => r.answer(run(r)))
    eventually(rig.cursor shouldBe BigInt(256))
    rig.noRequest()
    testKit.stop(rig.downloader)
  }

  it should "store nothing of a held response when the range below it is rejected, and blame only the peer that served the invalid header" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = new Rig(mordorCheck, peers = 2, slots = 2, window = 2)
    val Seq(first, second) = rig.nextRequests(2): @unchecked
    (first.from, second.from) shouldBe (BigInt(1), BigInt(33))

    second.answer(run(second))
    // the last header of the first range breaks the difficulty rule
    first.answer(run(first.from, first.max, at = Some(BigInt(32)), edit = _.copy(difficulty = Difficulty(BigInt(1)))))
    eventually(rig.blacklist.added.map(_._1) shouldBe Vector(first.peerId))
    rig.blacklist.added.map(_._2) shouldBe Vector(BlacklistReason.BlockHeaderValidationFailed)
    rig.cursor shouldBe BigInt(0)
    rig.stored(1) shouldBe None
    rig.stored(33) shouldBe None

    // the first range is asked again of the other peer; with it stored, the held response follows
    val again = rig.nextRequest()
    again.from shouldBe BigInt(1)
    again.peerId shouldBe second.peerId
    again.answer(run(again))
    eventually(rig.cursor shouldBe BigInt(64))
    rig.blacklist.added.map(_._1) shouldBe Vector(first.peerId)
    testKit.stop(rig.downloader)
  }

  it should "check a held response against the stored tip when the cursor reaches it, and blame its own peer" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = new Rig(HeaderChainCheck.LinkOnly, peers = 2, slots = 2, window = 2)
    val Seq(first, second) = rig.nextRequests(2): @unchecked

    // the held response is a chain, and not one that extends what the range below it stores
    second.answer(forkedFrom(elsewhere, second.from, second.max))
    rig.noRequest()
    rig.blacklist.added shouldBe empty // nothing is known against it until its parent is stored

    first.answer(run(first))
    eventually(rig.blacklist.added shouldBe Vector(second.peerId -> BlacklistReason.ErrorInBlockHeaders))
    rig.cursor shouldBe BigInt(32)
    rig.stored(33) shouldBe None

    val again = rig.nextRequest()
    again.from shouldBe BigInt(33)
    again.peerId shouldBe first.peerId
    testKit.stop(rig.downloader)
  }

  it should "not ask a peer that had nothing for a range ahead for that range or above, and still ask it for lower ones" taggedAs UnitTest in {
    val rig = new Rig(HeaderChainCheck.LinkOnly, peers = 2, slots = 2, window = 2)
    val Seq(first, second) = rig.nextRequests(2): @unchecked
    second.from shouldBe BigInt(33)

    // a peer that is itself syncing: nothing from block 33. It is free again, and is not asked for that range
    second.answer(Nil)
    rig.noRequest()

    // the range below it is late: the peer without block 33 is asked for it, having shown nothing about blocks 1..32
    rig.clock.addAndGet(2000)
    rig.dispatch()
    val lower = rig.nextRequest()
    (lower.peerId, lower.from) shouldBe (second.peerId, BigInt(1))
    lower.answer(run(lower))
    eventually(rig.cursor shouldBe BigInt(32))

    // the cursor has reached the range it lacks: it is asked for nothing, and the other peer is still busy
    rig.dispatch()
    rig.noRequest()
    first.answer(run(first)) // late, of no use, and no fault
    val next = rig.nextRequest()
    (next.peerId, next.from) shouldBe (first.peerId, BigInt(33))
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "ask a second peer for the range above the cursor only when its answer is late" taggedAs UnitTest in {
    val rig = new Rig(HeaderChainCheck.LinkOnly, peers = 2, slots = 2, window = 1)
    val first = rig.nextRequest()
    first.from shouldBe BigInt(1)
    rig.dispatch()
    rig.noRequest() // a window of one: one range at a time, and its answer is not late yet

    rig.clock.addAndGet(2000)
    rig.dispatch()
    val hedge = rig.nextRequest()
    (hedge.from, hedge.max) shouldBe (first.from, first.max)
    hedge.peerId should not be first.peerId

    // the second answers first, and is asked for the next range (the first peer has not answered)
    hedge.answer(run(hedge))
    val next = rig.nextRequest()
    (next.peerId, next.from) shouldBe (hedge.peerId, BigInt(33))
    rig.cursor shouldBe BigInt(32)

    // the first peer's late answer is of no use, and no fault: when the next range is late it is asked for it
    first.answer(run(first))
    rig.clock.addAndGet(2000)
    eventually {
      rig.dispatch()
      rig.requestWithin(200.millis).map(r => r.peerId -> r.from) shouldBe Some(first.peerId -> BigInt(33))
    }
    rig.cursor shouldBe BigInt(32)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "ask another peer when the peer asked for the range above the cursor keeps answering with nothing usable" taggedAs UnitTest in {
    val rig = new Rig(HeaderChainCheck.LinkOnly, peers = 2, slots = 2, window = 1)
    var useless = rig.nextRequest()
    val idle = rig.peerIds.find(_ != useless.peerId).get
    // it answers at once, each time, with headers that begin above the range it was asked for: dropped without
    // blame, and it is asked again. A second request timed from its latest request would never be sent.
    (1 to 3).foreach { _ =>
      rig.clock.addAndGet(600)
      useless.answer(run(useless.from + 8, 8))
      useless = rig.nextRequest()
      (useless.peerId, useless.from) should not be (idle, BigInt(1))
    }
    // 2 s since the range was first asked for: the other peer is asked too
    rig.clock.addAndGet(200)
    rig.dispatch()
    val other = rig.nextRequest()
    (other.peerId, other.from) shouldBe (idle, BigInt(1))
    other.answer(run(other))
    eventually(rig.cursor shouldBe BigInt(32))
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "reject at once a response for a range ahead that is not a chain, and not hold it" taggedAs UnitTest in {
    val rig = new Rig(HeaderChainCheck.LinkOnly, peers = 2, slots = 2, window = 2)
    val Seq(first, second) = rig.nextRequests(2): @unchecked

    // header 40 does not name header 39: known without the parent of the range
    second.answer(run(second.from, second.max, at = Some(BigInt(40)), edit = _.copy(parentHash = elsewhere)))
    eventually(rig.blacklist.added shouldBe Vector(second.peerId -> BlacklistReason.ErrorInBlockHeaders))
    rig.cursor shouldBe BigInt(0)

    // nothing of it was held: with the first range stored, the second is asked for again
    first.answer(run(first))
    eventually(rig.cursor shouldBe BigInt(32))
    val again = rig.nextRequest()
    (again.peerId, again.from) shouldBe (first.peerId, BigInt(33))
    testKit.stop(rig.downloader)
  }

  // B-307: a peer on another chain than the branch the sync is bound to is left alone, not blamed. With several
  // ranges outstanding it may have more than one answer held or on its way when the first is refused.
  it should "drop, without blame, the other responses of a peer refused for the branch the sync is bound to" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // another chain from block 33
    val fork = forkedFrom(fromGenesis(32).hash, BigInt(33), BigInt(96))
    def forked(request: Rig#HeaderRequest): Seq[BlockHeader] =
      fork.slice((request.from - 33).toInt, (request.from - 33 + request.max).toInt)

    val rig = new Rig(
      HeaderChainCheck.LinkOnly,
      peers = 3,
      slots = 3,
      window = 4,
      prepare = _.putPivotOnBranch(PivotOnBranch(64, fromGenesis(64).hash.value)).commit()
    )
    val Seq(r1, r2, r3) = rig.nextRequests(3): @unchecked
    (r1.from, r2.from, r3.from) shouldBe (BigInt(1), BigInt(33), BigInt(65))

    // the peer on the other chain answers its range, which is held, and is asked for the fourth, which is held too
    r2.answer(forked(r2))
    val r4 = rig.nextRequest()
    (r4.peerId, r4.from) shouldBe (r2.peerId, BigInt(97))
    r4.answer(forked(r4))
    rig.noRequest()

    // the first range is stored; the held 33..64 holds another block at 64: refused, its peer left alone
    r1.answer(run(r1))
    val again = rig.nextRequest()
    (again.peerId, again.from) shouldBe (r1.peerId, BigInt(33))
    rig.cursor shouldBe BigInt(32)
    rig.blacklist.added shouldBe empty

    // the branch's own chain arrives: 33..64, then the held 65..96; the refused peer's 97..128 is no longer held
    // (it would fail the parent link at 97, and blame a peer that follows another chain honestly)
    r3.answer(run(r3))
    again.answer(run(again))
    eventually(rig.cursor shouldBe BigInt(96))
    val fourth = rig.nextRequests(2).head
    fourth.from shouldBe BigInt(97)
    fourth.peerId should not be r2.peerId
    fourth.answer(run(fourth))
    eventually(rig.cursor shouldBe BigInt(128))
    rig.stored(97) shouldBe Some(fromGenesis(97))
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "leave half the budget to bodies and receipts once they are fetched too" taggedAs UnitTest in {
    val rig = new Rig(HeaderChainCheck.LinkOnly, peers = 4, slots = 4, window = 4, deferred = false)
    // nothing to fetch but headers yet: they take the whole budget
    val requests = rig.nextRequests(4)
    requests.map(_.from) shouldBe Seq(1, 33, 65, 97).map(BigInt(_))

    // the first range is stored, and its bodies and receipts wait: of the slot it frees, none goes to a header
    // (three are in flight, over half the budget of four)
    requests.head.answer(run(requests.head))
    eventually(rig.cursor shouldBe BigInt(32))
    rig.nextSend().message.underlyingMsg shouldBe a[ETHPackets.GetBlockBodies]
    testKit.stop(rig.downloader)
  }

  it should "not hold a response to a request sent before a rewind" taggedAs UnitTest in {
    val rig = new Rig(HeaderChainCheck.LinkOnly, peers = 2, slots = 2, window = 2)
    val Seq(first, second) = rig.nextRequests(2): @unchecked
    first.answer(run(first))
    eventually(rig.cursor shouldBe BigInt(32))
    val third = rig.nextRequest() // 65.., of the peer that answered
    third.from shouldBe BigInt(65)

    val replies = TestProbe()
    rig.downloader ! ChainDownloader.RewindTo(fromGenesis(16), replies.ref)
    replies.expectMsg(ChainDownloader.Rewound(BigInt(16)))
    rig.cursor shouldBe BigInt(16)

    // the answer to the request for 33.. sent before the rewind: its range no longer follows the cursor, and it is
    // dropped as any response that leaves a gap is
    second.answer(run(second))
    val again = rig.nextRequest()
    again.from shouldBe BigInt(17)
    again.answer(run(again)) // 17..48
    eventually(rig.cursor shouldBe again.from + again.max - 1)
    // had the old answer (33..64) been held, the cursor would have run on to 64
    val after = rig.nextRequest()
    after.from shouldBe BigInt(49)
    rig.cursor shouldBe BigInt(48)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }
