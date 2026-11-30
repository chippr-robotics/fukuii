package com.chipprbots.ethereum.blockchain.sync.snap

import java.net.InetSocketAddress

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.Blacklist
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistId
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistReason
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerSelector
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.MessageClassifier
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.PeerDisconnectedClassifier
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.testing.Tags.*

/** B-552 (spec 018 C9a, T310): the backfill asks each peer only for the blocks it advertises, and an empty answer is
  * blamed only on a peer that said it held them.
  *
  * go-ethereum nodes run with `--history.chain=postmerge` answer empty for pre-merge bodies and receipts, honestly. The
  * backfill used to blacklist a peer for any empty answer, and lost every such peer. Now an eth/69+ peer is asked only
  * for blocks inside the range it advertised in its Status and its BlockRangeUpdates; an empty answer from an eth/68
  * peer (no range) or from a peer whose range moved since the request puts the peer aside for those blocks for a while
  * (go-ethereum `MarkLacking`, with an expiry), and only a peer that advertised the blocks and still does is
  * blacklisted.
  *
  * Time is a variable the specs advance (`nowMs`): nothing sleeps. A reply is delivered the way the event bus does.
  */
class BackfillPeerRangeSpec
    extends ScalaTestWithActorTestKit()
    with AnyFlatSpecLike
    with Matchers
    with Eventually
    with TestSyncConfig:

  implicit private val classicSystem: org.apache.pekko.actor.ActorSystem = system.classicSystem

  private val LackingBackoff: FiniteDuration = 10.seconds

  final private case class PeerDef(id: String, capability: Capability, range: Option[(BigInt, BigInt)])

  final private case class Sent(peerId: PeerId, requestId: BigInt, hashes: Seq[ByteString], isReceipts: Boolean)

  /** A blacklist that remembers what it was asked to add. */
  final private class RecordingBlacklist extends Blacklist:
    private val delegate = CacheBasedBlacklist.empty(1000)
    @volatile private var recorded: Vector[(BlacklistId, BlacklistReason)] = Vector.empty
    def addedReasons: Vector[(BlacklistId, BlacklistReason)] = recorded
    override def isBlacklisted(id: BlacklistId): Boolean = delegate.isBlacklisted(id)
    override def add(id: BlacklistId, duration: FiniteDuration, reason: BlacklistReason): Unit =
      recorded :+= (id -> reason)
      delegate.add(id, duration, reason)
    override def remove(id: BlacklistId): Unit = delegate.remove(id)
    override def keys: Set[BlacklistId] = delegate.keys

  /** A downloader over a stored chain of headers (blocks 1..`chainLength`) with `peerDefs` connected, bodies or
    * receipts missing as chosen, three hashes to a request.
    */
  final private class Harness(
      peerDefs: Seq[PeerDef],
      chainLength: Int,
      missing: Missing,
      deferred: Boolean = false
  ):
    @volatile var now: Long = 1_000_000L
    val blacklist = new RecordingBlacklist
    val storage: EphemBlockchainTestSetup = new EphemBlockchainTestSetup {}
    val chain: List[Block] = BlockHelpers.generateChain(chainLength, BlockHelpers.genesis)
    chain.map(_.number.value) shouldBe (1 to chainLength).map(BigInt(_))

    def hashOf(number: Int): ByteString = chain(number - 1).hash.value
    def hashesOf(numbers: Range): Seq[ByteString] = numbers.map(hashOf)

    private val appState = storage.storagesInstance.storages.appStateStorage
    chain.foreach { block =>
      val writer = storage.blockchainWriter
      val withBody =
        if missing == Missing.Bodies then writer.storeBlockHeader(block.header)
        else writer.storeBlockHeader(block.header).and(writer.storeBlockBody(block.header.hash, block.body))
      val update =
        if missing == Missing.Receipts then withBody
        else withBody.and(writer.storeReceipts(block.header.hash, Seq.empty))
      update.commit()
    }
    appState.putBackfillBestHeader(BigInt(chainLength)).commit()

    val networkPeerManager: TestProbe = TestProbe()
    val peerEventBus: TestProbe = TestProbe()
    private val replyToProbe = TestProbe()

    private def statusOf(peerDef: PeerDef): RemoteStatus =
      RemoteStatus(
        peerDef.capability,
        1,
        ChainWeight.totalDifficultyOnly(1),
        ByteString("best-hash"),
        ByteString("genesis-hash"),
        latestBlock = peerDef.range.map(_._2),
        earliestBlock = peerDef.range.map(_._1)
      )

    private def peerOf(peerDef: PeerDef): Peer =
      Peer(
        PeerId(peerDef.id),
        new InetSocketAddress("127.0.0.1", 0),
        TestProbe(peerDef.id).ref,
        incomingConnection = false
      )

    @volatile private var peers: Map[String, (Peer, PeerInfo)] = peerDefs.map { peerDef =>
      val status = statusOf(peerDef)
      peerDef.id -> (peerOf(peerDef) -> PeerInfo(status, status.chainWeight, true, BigInt(1000), status.bestHash))
    }.toMap

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit.spawn(
      ChainDownloader(
        headerChainCheck = HeaderChainCheck.LinkOnly,
        blockchainReader = storage.blockchainReader,
        blockchainWriter = storage.blockchainWriter,
        appStateStorage = appState,
        networkPeerManager = networkPeerManager.ref,
        peerEventBus = peerEventBus.ref,
        syncConfig = defaultSyncConfig.copy(
          blockBodiesPerRequest = 3,
          receiptsPerRequest = 3,
          blacklistDuration = 10.minutes
        ),
        replyTo = replyToProbe.ref,
        maxConcurrentRequests = 8,
        blacklist = blacklist,
        deferBodiesAndReceipts = deferred,
        nowMs = () => now,
        lackingBackoff = LackingBackoff
      ),
      s"backfill-peer-range-${System.nanoTime()}"
    )

    // The peer-list poll is answered; the reply address is kept to change what the peers advertise later.
    private val peerListReplyTo: TypedActorRef[NetworkPeerManagerActor.HandshakedPeers] =
      networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds).replyTo
    peerListReplyTo ! NetworkPeerManagerActor.HandshakedPeers(peers.values.map { case (peer, info) =>
      peer -> info
    }.toMap)
    // One subscribe per peer is the last step of registering it: the peers are known once all are seen.
    private val disconnectAdapters: Map[PeerId, TypedActorRef[PeerEvent]] =
      peerDefs.map { _ =>
        val sub = peerEventBus.expectMsgType[SubscribeCmd](5.seconds)
        sub.to match
          case PeerDisconnectedClassifier(PeerSelector.WithId(id)) => id -> sub.subscriber
          case other => fail(s"expected a disconnect subscription, got $other")
      }.toMap

    // NetworkPeerManagerActor's answer to a peer-list ask: the peers as they are now, with the range of the last
    // BlockRangeUpdate each sent. The downloader's own copy is only as new as its last refresh (none, in these specs).
    networkPeerManager.setAutoPilot(
      new org.apache.pekko.testkit.TestActor.AutoPilot:
        def run(sender: org.apache.pekko.actor.ActorRef, msg: Any): org.apache.pekko.testkit.TestActor.AutoPilot =
          msg match
            case NetworkPeerManagerActor.GetHandshakedPeersCmd(replyTo) =>
              replyTo ! NetworkPeerManagerActor.HandshakedPeers(peers.values.map { case (p, i) => p -> i }.toMap)
            case _ => ()
          this
    )
    networkPeerManager.ignoreMsg { case _: NetworkPeerManagerActor.GetHandshakedPeersCmd => true }

    /** A BlockRangeUpdate from a peer: NetworkPeerManagerActor has its new range at once; the downloader's copy of the
      * peer list does not, until it asks again.
      */
    def advertise(id: String, range: (BigInt, BigInt)): Unit =
      val (peer, info) = peers(id)
      val status = info.remoteStatus.copy(earliestBlock = Some(range._1), latestBlock = Some(range._2))
      peers += id -> (peer -> info.copy(remoteStatus = status))

    /** The peer disconnects: the downloader is told as the event bus tells it. */
    def disconnect(id: String): Unit =
      disconnectAdapters(PeerId(id)) ! PeerEvent.PeerDisconnected(PeerId(id))
      progress()

    /** The peers, connected again, are in the peer list the downloader is sent next. */
    def reconnect(): Unit =
      peerListReplyTo ! NetworkPeerManagerActor.HandshakedPeers(peers.values.map { case (p, i) => p -> i }.toMap)
      progress()

    def start(): Unit =
      downloader ! ChainDownloader.Start(BigInt(chainLength))
      downloader ! ChainDownloader.BoostConcurrency(8) // a dispatch now, not at the next tick

    def dispatchNow(): Unit = downloader ! ChainDownloader.BoostConcurrency(8)

    def progress(): ChainDownloader.Progress =
      val probe = TestProbe()
      downloader ! ChainDownloader.GetProgress(probe.ref.toTyped[ChainDownloader.Progress])
      probe.expectMsgType[ChainDownloader.Progress](3.seconds)

    private def toSent(cmd: NetworkPeerManagerActor.SendMessageCmd): Sent = cmd.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(id, hashes)   => Sent(cmd.peerId, id, hashes, isReceipts = false)
      case ETHPackets.GetReceipts(id, hashes)      => Sent(cmd.peerId, id, hashes, isReceipts = true)
      case ETHPackets.GetReceipts70(id, _, hashes) => Sent(cmd.peerId, id, hashes, isReceipts = true)
      case other                                   => fail(s"expected a request for bodies or receipts, got $other")

    /** The next `n` requests the downloader sent, by peer. */
    def requests(n: Int): Map[String, Sent] =
      (1 to n)
        .map(_ => toSent(networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)))
        .map(sent => sent.peerId.value -> sent)
        .toMap

    def noRequest(): Unit = networkPeerManager.msgAvailable shouldBe false

    /** The adapter the request handler of `peerId` subscribed with for the reply. */
    private def replyAddress(peerId: PeerId, code: Int): TypedActorRef[PeerEvent] =
      @annotation.tailrec
      def next(): TypedActorRef[PeerEvent] =
        peerEventBus.expectMsgType[Any](5.seconds) match
          case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(id)), ref)
              if id == peerId && codes.contains(code) =>
            ref
          case _ => next()
      next()

    /** The peer answers the request with nothing. */
    def answerEmpty(sent: Sent, capability: Capability): Unit =
      val code = if sent.isReceipts then Codes.ReceiptsCode else Codes.BlockBodiesCode
      val reply: com.chipprbots.ethereum.network.p2p.Message =
        if !sent.isReceipts then ETHPackets.BlockBodies(sent.requestId, Nil)
        else
          capability match
            case Capability.ETH70 => ETHPackets.Receipts70(sent.requestId, false, RLPList())
            case Capability.ETH69 => ETHPackets.Receipts69(sent.requestId, RLPList())
            case _                => ETHPackets.Receipts68(sent.requestId, RLPList())
      replyAddress(sent.peerId, code) ! PeerEvent.MessageFromPeer(reply, sent.peerId)

    /** Waits until the downloader has the hashes of `count` blocks queued again (an answer has been handled). */
    def awaitQueued(count: Int, receipts: Boolean = false): Unit =
      eventually {
        val p = progress()
        (if receipts then p.receiptsQueued else p.bodiesQueued) shouldBe count
      }

    def stop(): Unit = testKit.stop(downloader)

  private enum Missing:
    case Bodies, Receipts

  // ── routing: only inside the advertised range ───────────────────────────────────────────────────────

  "ChainDownloader (backfill)" should "ask an eth/69 peer only for blocks from its advertised earliest block" taggedAs UnitTest in {
    val h = new Harness(Seq(PeerDef("p69", Capability.ETH69, Some((BigInt(5), BigInt(100))))), 8, Missing.Bodies)
    h.start()
    // blocks 1-4 are below the peer's earliest: the first batch of three begins at 5, not at 1
    h.requests(1)("p69").hashes shouldBe h.hashesOf(5 to 7)
    h.progress().bodiesQueued shouldBe 5 // 1-4 and 8 stay queued for a peer that has them
    h.stop()
  }

  it should "ask an eth/69 peer only for blocks up to its advertised latest block" taggedAs UnitTest in {
    val h = new Harness(Seq(PeerDef("p69", Capability.ETH69, Some((BigInt(1), BigInt(2))))), 8, Missing.Bodies)
    h.start()
    h.requests(1)("p69").hashes shouldBe h.hashesOf(1 to 2)
    h.stop()
  }

  it should "ask an eth/69 peer for receipts only inside its advertised range as well" taggedAs UnitTest in {
    val h = new Harness(Seq(PeerDef("p69", Capability.ETH69, Some((BigInt(5), BigInt(100))))), 8, Missing.Receipts)
    h.start()
    h.requests(1)("p69").hashes shouldBe h.hashesOf(5 to 7)
    h.stop()
  }

  it should "ask an eth/68 peer, which advertises no range, from the front of the queue, and a pruned peer for the rest" taggedAs UnitTest in {
    val h = new Harness(
      Seq(
        PeerDef("p68", Capability.ETH68, None),
        PeerDef("p69", Capability.ETH69, Some((BigInt(5), BigInt(100))))
      ),
      8,
      Missing.Bodies
    )
    h.start()
    val sent = h.requests(2)
    sent("p68").hashes shouldBe h.hashesOf(1 to 3)
    sent("p69").hashes shouldBe h.hashesOf(5 to 7)
    h.stop()
  }

  // ── an empty answer: skip with an expiry, or blacklist ──────────────────────────────────────────────

  it should "pass an eth/68 peer over, not blacklist it, for the blocks it answered empty for, and ask it for others" taggedAs UnitTest in {
    val h = new Harness(Seq(PeerDef("p68", Capability.ETH68, None)), 6, Missing.Bodies)
    h.start()
    val first = h.requests(1)("p68")
    first.hashes shouldBe h.hashesOf(1 to 3)

    h.answerEmpty(first, Capability.ETH68)

    // 1-3 are put aside for it; it is asked for 4-6 at once, and is no blacklisted peer
    h.requests(1)("p68").hashes shouldBe h.hashesOf(4 to 6)
    h.blacklist.addedReasons shouldBe empty
    h.blacklist.isBlacklisted(PeerId("p68")) shouldBe false
    h.stop()
  }

  it should "ask the peer again once the time it is passed over for has lapsed, and not before" taggedAs UnitTest in {
    val h = new Harness(Seq(PeerDef("p68", Capability.ETH68, None)), 3, Missing.Bodies)
    h.start()
    val first = h.requests(1)("p68")
    h.answerEmpty(first, Capability.ETH68)
    h.awaitQueued(3)
    h.noRequest()

    // not before the time is up
    h.now += (LackingBackoff - 1.second).toMillis
    h.dispatchNow()
    h.progress()
    h.noRequest()

    // an honest peer that was merely behind is asked again
    h.now += 2.seconds.toMillis
    h.dispatchNow()
    h.requests(1)("p68").hashes shouldBe h.hashesOf(1 to 3)
    h.blacklist.addedReasons shouldBe empty
    h.stop()
  }

  it should "pass a peer over, not blacklist it, when its range moved since the request (a stale range)" taggedAs UnitTest in {
    val h = new Harness(Seq(PeerDef("p69", Capability.ETH69, Some((BigInt(1), BigInt(100))))), 3, Missing.Bodies)
    h.start()
    val first = h.requests(1)("p69")
    first.hashes shouldBe h.hashesOf(1 to 3)

    // The peer pruned after the request left, and sent a BlockRangeUpdate: its earliest block is now 3. The downloader's
    // peer list has not been refreshed since (it still has 1), and the peer answers empty at once.
    h.advertise("p69", (BigInt(3), BigInt(100)))
    h.answerEmpty(first, Capability.ETH69)

    // the range is read live when the reply comes in, not from the old peer list: no blame
    h.awaitQueued(3)
    h.blacklist.addedReasons shouldBe empty
    h.blacklist.isBlacklisted(PeerId("p69")) shouldBe false
    h.noRequest() // and the peer is not asked for the same blocks again
    h.stop()
  }

  it should "forget what a peer is passed over for when the peer disconnects" taggedAs UnitTest in {
    val h = new Harness(Seq(PeerDef("p68", Capability.ETH68, None)), 3, Missing.Bodies)
    h.start()
    h.answerEmpty(h.requests(1)("p68"), Capability.ETH68)
    h.awaitQueued(3)
    h.noRequest() // passed over for blocks 1-3

    // gone, and back before the time has lapsed: nothing is held against it
    h.disconnect("p68")
    h.reconnect()
    h.dispatchNow()
    h.requests(1)("p68").hashes shouldBe h.hashesOf(1 to 3)
    h.stop()
  }

  it should "blacklist a peer that advertised the blocks, still advertises them, and answered empty for bodies" taggedAs UnitTest in {
    val h = new Harness(Seq(PeerDef("p69", Capability.ETH69, Some((BigInt(1), BigInt(100))))), 3, Missing.Bodies)
    h.start()
    val first = h.requests(1)("p69")
    h.answerEmpty(first, Capability.ETH69)

    eventually(h.blacklist.isBlacklisted(PeerId("p69")) shouldBe true)
    h.blacklist.addedReasons.map(_._2) match
      case Vector(_: BlacklistReason.EmptyBlockBodies) => succeed
      case other                                       => fail(s"expected one EmptyBlockBodies, got $other")
    h.stop()
  }

  // The three receipts handlers (eth/68, eth/69, eth/70) end an empty answer the same way as bodies do.
  private val receiptCases: Seq[(Capability, Boolean)] = Seq(
    (Capability.ETH69, true),
    (Capability.ETH70, true),
    (Capability.ETH69, false),
    (Capability.ETH70, false)
  )

  receiptCases.foreach { case (capability, rangeMoved) =>
    val what = if rangeMoved then "passes a peer over when its range moved" else "blacklists a peer that kept its range"
    it should s"for receipts from an $capability peer: $what" taggedAs UnitTest in {
      val h = new Harness(Seq(PeerDef("p", capability, Some((BigInt(1), BigInt(100))))), 3, Missing.Receipts)
      h.start()
      val first = h.requests(1)("p")
      first.isReceipts shouldBe true
      if rangeMoved then h.advertise("p", (BigInt(3), BigInt(100)))
      h.answerEmpty(first, capability)
      if rangeMoved then
        h.awaitQueued(3, receipts = true)
        h.blacklist.addedReasons shouldBe empty
      else
        eventually(h.blacklist.isBlacklisted(PeerId("p")) shouldBe true)
        h.blacklist.addedReasons.map(_._2) match
          case Vector(_: BlacklistReason.EmptyReceipts) => succeed
          case other                                    => fail(s"expected one EmptyReceipts, got $other")
      h.stop()
    }
  }

  it should "pass an eth/68 peer over, not blacklist it, when it answers a request for receipts with nothing" taggedAs UnitTest in {
    val h = new Harness(Seq(PeerDef("p68", Capability.ETH68, None)), 3, Missing.Receipts)
    h.start()
    val first = h.requests(1)("p68")
    h.answerEmpty(first, Capability.ETH68)
    h.awaitQueued(3, receipts = true)
    h.blacklist.addedReasons shouldBe empty
    h.stop()
  }

  // ── nothing to ask: a WARN, rate-limited ────────────────────────────────────────────────────────────

  it should "warn, at most once a minute, when no connected peer holds the queued blocks" taggedAs UnitTest in {
    val logs = new SnapLogCapture
    try
      val h = new Harness(Seq(PeerDef("p69", Capability.ETH69, Some((BigInt(50), BigInt(100))))), 3, Missing.Bodies)
      h.start()
      val (level, line) = logs.awaitEvent("none of the 1 connected peer(s) holds 3 queued bod")
      level.toString shouldBe "WARN"
      line should include("the lowest at block 1")
      h.noRequest() // nothing could be asked of the one peer

      // once a minute, not at each tick
      logs.clear()
      h.dispatchNow()
      h.progress()
      logs.contains("none of the 1 connected peer(s)") shouldBe false
      h.now += 61.seconds.toMillis
      h.dispatchNow()
      logs.awaitLine("none of the 1 connected peer(s) holds 3 queued bod")
      h.stop()
    finally logs.close()
  }

  it should "not warn while some connected peer holds the blocks" taggedAs UnitTest in {
    val logs = new SnapLogCapture
    try
      val h = new Harness(
        Seq(
          PeerDef("p69", Capability.ETH69, Some((BigInt(50), BigInt(100)))),
          PeerDef("p68", Capability.ETH68, None)
        ),
        3,
        Missing.Bodies
      )
      h.start()
      h.requests(1)("p68").hashes shouldBe h.hashesOf(1 to 3)
      h.progress()
      logs.contains("none of the") shouldBe false
      h.stop()
    finally logs.close()
  }
