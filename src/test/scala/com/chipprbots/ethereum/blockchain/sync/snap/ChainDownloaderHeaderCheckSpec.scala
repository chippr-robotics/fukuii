package com.chipprbots.ethereum.blockchain.sync.snap

import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe as TypedTestProbe
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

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
import com.chipprbots.ethereum.consensus.pow.EthashCacheProvider
import com.chipprbots.ethereum.consensus.pow.EthashLightCache
import com.chipprbots.ethereum.consensus.pow.EthashSealPrewarm
import com.chipprbots.ethereum.consensus.pow.validators.PoWBlockHeaderValidator
import com.chipprbots.ethereum.consensus.validators.BlockHeaderError
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValidatorSkeleton
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.pathstate.PivotOnBranch
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.Difficulty
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.ledger.BlockValidation.SealsAhead
import com.chipprbots.ethereum.network.NetworkPeerManagerActor
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerEventBusActor
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerEvent
import com.chipprbots.ethereum.network.PeerEventBusActor.PeerSelector
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscribeCmd
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.MessageClassifier
import com.chipprbots.ethereum.network.PeerEventBusActor.SubscriptionClassifier.PeerDisconnectedClassifier
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.Codes
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.testing.LogCapture
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** The SNAP header download's checks on what it stores, driven through the wire protocol with real mined Mordor headers
  * from genesis: a validated chain stores a response only when every header passes the block-import rules against its
  * parent (seals sampled with an injected, fixed sequence); a response with an invalid header stores nothing, the peer
  * that served it is blacklisted and the same range is asked of another peer. The parent-link-only check (ETH) keeps
  * its behaviour.
  */
class ChainDownloaderHeaderCheckSpec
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
  private val peerA = PeerId("header-peer-a")
  private val peerB = PeerId("header-peer-b")
  private val peerC = PeerId("header-peer-c")

  /** Validated as block import validates Mordor, seals sampled at a fixed position (the first of each 16). */
  private def mordorCheck: HeaderChainCheck =
    new HeaderChainCheck.Validated(PoWBlockHeaderValidator, mordorConfig, sealSampleWindow = 16, random = _ => 0)

  final private class RecordingBlacklist extends Blacklist:
    private val delegate = CacheBasedBlacklist.empty(100)
    @volatile var added: Vector[(BlacklistId, BlacklistReason)] = Vector.empty
    @volatile var durations: Vector[FiniteDuration] = Vector.empty
    override def isBlacklisted(id: BlacklistId): Boolean = delegate.isBlacklisted(id)
    override def add(id: BlacklistId, duration: FiniteDuration, reason: BlacklistReason): Unit =
      added :+= (id -> reason)
      durations :+= duration
      delegate.add(id, duration, reason)
    override def remove(id: BlacklistId): Unit = delegate.remove(id)
    override def keys: Set[BlacklistId] = delegate.keys

  final private class Rig(
      check: HeaderChainCheck,
      target: BigInt,
      perRequest: Int,
      deferred: Boolean,
      prepare: Rig => Unit,
      genesisHeader: BlockHeader = genesis,
      // A restarted download shares the stores of the one before it.
      val storage: EphemBlockchainTestSetup = new EphemBlockchainTestSetup {},
      nowMs: () => Long = () => System.currentTimeMillis(),
      // One request in flight at a time, unless a test says otherwise: each response decides the next request.
      concurrency: Int = 1,
      peers: Seq[PeerId] = Seq(peerA, peerB),
      // The first peer list is empty when false: `peersArrive` sends the peers.
      connected: Boolean = true
  ):
    val appState: AppStateStorage = storage.storagesInstance.storages.appStateStorage
    val blacklist = new RecordingBlacklist
    // The node's shared sync blacklist, as SNAP and the standalone backfill pass it.
    val shared = new RecordingBlacklist
    val networkPeerManager: TestProbe = TestProbe()
    val peerEventBus: TestProbe = TestProbe()

    // What SNAP's start leaves: the genesis block with its weight.
    storage.blockchainWriter.save(
      Block(genesisHeader, BlockBody.empty),
      Nil,
      ChainWeight.totalDifficultyOnly(genesisHeader.difficulty.value),
      saveAsBestBlock = true
    )
    prepare(this)

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit.spawn(
      ChainDownloader(
        blockchainReader = storage.blockchainReader,
        blockchainWriter = storage.blockchainWriter,
        appStateStorage = appState,
        networkPeerManager = networkPeerManager.ref,
        peerEventBus = peerEventBus.ref,
        syncConfig = defaultSyncConfig.copy(blockHeadersPerRequest = perRequest, blacklistDuration = 60.seconds),
        replyTo = TestProbe().ref,
        maxConcurrentRequests = concurrency,
        blacklist = blacklist,
        deferBodiesAndReceipts = deferred,
        headerChainCheck = check,
        sharedBlacklist = Some(shared),
        nowMs = nowMs
      ),
      s"chain-downloader-header-check-${System.nanoTime()}"
    )

    private def peer(id: PeerId): Peer =
      Peer(id, new InetSocketAddress("127.0.0.1", 0), TestProbe(id.value).ref, incomingConnection = false)
    private val status =
      RemoteStatus(
        Capability.ETH68,
        63,
        ChainWeight.totalDifficultyOnly(1),
        ByteString("best"),
        genesisHeader.hash.value
      )
    private val info = PeerInfo(status, status.chainWeight, forkAccepted = true, BigInt(10_000_000), status.bestHash)

    private val peerList =
      networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds).replyTo

    /** The peers connect. */
    def peersArrive(): Unit =
      peerList ! NetworkPeerManagerActor.HandshakedPeers(peers.map(peer(_) -> info).toMap)
      peers.map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds).to).toSet shouldBe
        peers.map(id => PeerDisconnectedClassifier(PeerSelector.WithId(id))).toSet
      ()

    if connected then peersArrive() else peerList ! NetworkPeerManagerActor.HandshakedPeers(Map.empty)
    networkPeerManager.ignoreMsg { case _: NetworkPeerManagerActor.GetHandshakedPeersCmd => true }

    downloader ! ChainDownloader.Start(target)
    downloader ! ChainDownloader.BoostConcurrency(concurrency) // dispatch now (the start timer waits 2 s)

    final case class HeaderRequest(peerId: PeerId, requestId: BigInt, from: BigInt, max: BigInt):
      def answer(headers: Seq[BlockHeader]): Unit =
        responder(peerId) ! PeerEvent.MessageFromPeer(ETHPackets.BlockHeaders(requestId, headers), peerId)

    /** The next header request the downloader sends. */
    def nextRequest(): HeaderRequest =
      val send = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](15.seconds)
      send.message.underlyingMsg match
        case ETHPackets.GetBlockHeaders(id, Left(from), max, _, _) => HeaderRequest(send.peerId, id, from, max)
        case other                                                 => fail(s"expected a header request, got $other")

    // Header-reply subscriptions seen and not answered yet: with two requests in flight they come in either order.
    private var subscribed: Vector[(PeerId, TypedActorRef[PeerEvent])] = Vector.empty

    // The request handler's subscription for the header reply from `peerId` (it subscribes before it sends).
    @scala.annotation.tailrec
    private def responder(peerId: PeerId): TypedActorRef[PeerEvent] =
      subscribed.indexWhere(_._1 == peerId) match
        case -1 =>
          peerEventBus.expectMsgType[PeerEventBusActor.Command](5.seconds) match
            case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(p)), ref)
                if codes.contains(Codes.BlockHeadersCode) =>
              subscribed :+= (p -> ref)
            case _ => ()
          responder(peerId)
        case i =>
          val ref = subscribed(i)._2
          subscribed = subscribed.patch(i, Nil, 1)
          ref

    def cursor: BigInt = appState.getBackfillBestHeader()

  /** The run `from..from+max-1` of the fixture, with `edit` applied to the header at `at`. */
  private def run(from: BigInt, max: BigInt, at: Option[BigInt] = None, edit: BlockHeader => BlockHeader = identity) =
    fromGenesis.slice(from.toInt, (from + max).toInt).map(h => if at.contains(h.number.value) then edit(h) else h)

  private val otherRoot = TrieRoot(ByteString(Array.fill(32)(0x5a.toByte)))

  "ChainDownloader with a validated header chain" should "store a run of real mined Mordor headers from genesis" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = new Rig(mordorCheck, target = BigInt(256), perRequest = 64, deferred = true, _ => ())
    (0 until 4).foreach { i =>
      val req = rig.nextRequest()
      req.from shouldBe BigInt(1 + 64 * i)
      req.answer(run(req.from, req.max))
      eventually(rig.cursor shouldBe req.from + req.max - 1)
    }
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(fromGenesis(256).hash.value)
    rig.storage.blockchainReader.getBlockHeaderByNumber(256) shouldBe Some(fromGenesis(256))
    // Each stored weight is the parent's plus the header's difficulty, from genesis.
    rig.storage.blockchainReader.getChainWeightByHash(fromGenesis(256).hash).map(_.totalDifficulty.value) shouldBe
      Some(fromGenesis.map(_.difficulty.value).sum)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  // B-307 (c2; forge's design): after an escalation for a branch the sync's pivot is to be on the branch, and the
  // first answer at the branch's height decides the chain every later header stands on
  private val elsewhere = ByteString(Array.fill(32)(0x77.toByte))

  it should "store nothing of a response that holds another block at the height of the branch the sync is bound to, and ask another peer" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val clock = new java.util.concurrent.atomic.AtomicLong(1_763_300_000_000L)
    val rig = new Rig(
      mordorCheck,
      target = BigInt(256),
      perRequest = 64,
      deferred = true,
      r => r.appState.putPivotOnBranch(PivotOnBranch(64, elsewhere)).commit(),
      nowMs = () => clock.get()
    )
    val first = rig.nextRequest()
    first.answer(run(first.from, first.max))

    val again = rig.nextRequest()
    again.from shouldBe BigInt(1) // the same range again,
    again.peerId should not be first.peerId // from the other peer
    rig.cursor shouldBe BigInt(0)
    rig.storage.blockchainReader.getBlockHeaderByNumber(1) shouldBe None
    // a peer on another chain is not at fault
    rig.blacklist.added shouldBe empty
    rig.shared.added shouldBe empty
    // the wait for a peer that serves the branch began, and is written down
    rig.appState.getPivotOnBranch() shouldBe Some(PivotOnBranch(64, elsewhere, firstMissMillis = Some(clock.get())))

    // the other peer serves the same chain: refused too, and the wait is counted from the first
    val began = clock.get()
    clock.addAndGet(60_000)
    again.answer(run(again.from, again.max))
    eventually(rig.appState.getBackfillBestHeader() shouldBe BigInt(0))
    rig.networkPeerManager.expectNoMessage(300.millis) // both are left alone for a while
    rig.appState.getPivotOnBranch().flatMap(_.firstMissMillis) shouldBe Some(began)
    rig.cursor shouldBe BigInt(0)
    testKit.stop(rig.downloader)
  }

  it should "blame the peer, and begin no wait for the branch, when a header at the branch's height fails validation" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = new Rig(
      mordorCheck,
      target = BigInt(256),
      perRequest = 64,
      deferred = true,
      r => r.appState.putPivotOnBranch(PivotOnBranch(64, elsewhere)).commit()
    )
    val first = rig.nextRequest()
    first.answer(run(first.from, first.max, at = Some(BigInt(64)), _.copy(difficulty = Difficulty(BigInt(1)))))
    rig.nextRequest().peerId should not be first.peerId
    rig.blacklist.added shouldBe Vector(first.peerId -> BlacklistReason.BlockHeaderValidationFailed)
    rig.appState.getPivotOnBranch() shouldBe Some(PivotOnBranch(64, elsewhere))
    testKit.stop(rig.downloader)
  }

  it should "store the branch's block from a peer that serves it, and end the wait" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val onTheBranch = PivotOnBranch(64, fromGenesis(64).hash.value, firstMissMillis = Some(5L))
    val rig = new Rig(
      mordorCheck,
      target = BigInt(256),
      perRequest = 64,
      deferred = true,
      r => r.appState.putPivotOnBranch(onTheBranch).commit()
    )
    val first = rig.nextRequest()
    first.answer(run(first.from, first.max))
    eventually(rig.cursor shouldBe BigInt(64))
    // the requirement stands until the sync hands off; the wait is over
    rig.appState.getPivotOnBranch() shouldBe Some(onTheBranch.copy(firstMissMillis = None))
    testKit.stop(rig.downloader)
  }

  it should "end the requirement, and store what the peers serve, when none has served the branch for the whole wait" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val clock = new java.util.concurrent.atomic.AtomicLong(1_763_300_000_000L)
    val waiting = PivotOnBranch(64, elsewhere, firstMissMillis = Some(clock.get() - PivotAnchor.BranchWaitMillis))
    val rig = new Rig(
      mordorCheck,
      target = BigInt(256),
      perRequest = 64,
      deferred = true,
      r => r.appState.putPivotOnBranch(waiting).commit(),
      nowMs = () => clock.get()
    )
    val first = rig.nextRequest()
    first.answer(run(first.from, first.max))
    eventually(rig.cursor shouldBe BigInt(64))
    rig.appState.getPivotOnBranch() shouldBe None
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "reject a response with a difficulty-1 header, blacklist its peer and ask another peer for the range" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = new Rig(mordorCheck, target = BigInt(256), perRequest = 64, deferred = true, _ => ())
    val first = rig.nextRequest()
    first.from shouldBe BigInt(1)
    first.answer(run(first.from, first.max, at = Some(BigInt(64)), _.copy(difficulty = Difficulty(BigInt(1)))))

    val again = rig.nextRequest()
    again.from shouldBe BigInt(1) // the same range again,
    again.peerId should not be first.peerId // from the other peer
    rig.blacklist.added shouldBe Vector(first.peerId -> BlacklistReason.BlockHeaderValidationFailed)
    rig.cursor shouldBe BigInt(0) // nothing of the rejected response was stored
    rig.storage.blockchainReader.getBlockHeaderByNumber(1) shouldBe None

    again.answer(run(again.from, again.max))
    eventually(rig.cursor shouldBe BigInt(64))
    rig.storage.blockchainReader.getBlockHeaderByNumber(64) shouldBe Some(fromGenesis(64))
    testKit.stop(rig.downloader)
  }

  it should "reject a header with a fabricated state root on its real parent at the pivot (its seal is checked)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = new Rig(mordorCheck, target = BigInt(64), perRequest = 64, deferred = true, _ => ())
    val first = rig.nextRequest()
    val altered = run(first.from, first.max, at = Some(BigInt(64)), _.copy(stateRoot = otherRoot))
    altered.last.parentHash shouldBe fromGenesis(63).hash // a real parent; every rule but the seal holds
    first.answer(altered)

    val again = rig.nextRequest()
    again.from shouldBe BigInt(1)
    again.peerId should not be first.peerId
    rig.blacklist.added shouldBe Vector(first.peerId -> BlacklistReason.BlockHeaderValidationFailed)
    rig.cursor shouldBe BigInt(0)
    rig.storage.blockchainReader.getBlockHeaderByNumber(64) shouldBe None

    again.answer(run(again.from, again.max))
    eventually(rig.cursor shouldBe BigInt(64))
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(fromGenesis(64).hash.value)
    testKit.stop(rig.downloader)
  }

  it should "reject a whole response whose parent links break, without storing its linked prefix" taggedAs UnitTest in {
    val rig = new Rig(mordorCheck, target = BigInt(256), perRequest = 64, deferred = true, _ => ())
    val first = rig.nextRequest()
    first.answer(run(first.from, first.max, at = Some(BigInt(33)), _.copy(parentHash = fromGenesis(10).hash)))

    val again = rig.nextRequest()
    again.from shouldBe BigInt(1)
    rig.blacklist.added shouldBe Vector(first.peerId -> BlacklistReason.ErrorInBlockHeaders)
    rig.cursor shouldBe BigInt(0)
    testKit.stop(rig.downloader)
  }

  it should "continue a resumed download from its recorded tip, by hash, whatever the number index says" taggedAs UnitTest in {
    val rig = new Rig(
      mordorCheck,
      target = BigInt(150),
      perRequest = 64,
      deferred = true,
      r =>
        // What an earlier run of the download left: blocks 1..100, their weights, the cursor and the tip hash...
        val weights = fromGenesis.take(101).scanLeft(BigInt(0))(_ + _.difficulty.value).tail
        fromGenesis.slice(1, 101).zip(weights.drop(1)).foreach { case (h, w) =>
          r.storage.blockchainWriter
            .storeBlockHeader(h)
            .and(r.storage.blockchainWriter.storeChainWeight(h.hash, ChainWeight.totalDifficultyOnly(w)))
            .commit()
        }
        r.appState
          .putBackfillBestHeader(100)
          .and(r.appState.putBackfillBestHeaderHash(fromGenesis(100).hash.value))
          .commit()
        // ...then another writer named another header at the tip's height in the number index.
        r.storage.blockchainWriter.storeBlockHeader(fromGenesis(100).copy(stateRoot = otherRoot)).commit()
    )
    val req = rig.nextRequest()
    req.from shouldBe BigInt(101)
    rig.storage.blockchainReader.getBlockHeaderByNumber(100) shouldBe Some(fromGenesis(100)) // the entry was put back
    req.answer(run(req.from, req.max))
    eventually(rig.cursor shouldBe BigInt(150))
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "download again from genesis the headers a datadir stored without a recorded tip" taggedAs UnitTest in {
    val rig = new Rig(
      mordorCheck,
      target = BigInt(150),
      perRequest = 64,
      deferred = true,
      r =>
        fromGenesis.slice(1, 101).foreach(h => r.storage.blockchainWriter.storeBlockHeader(h).commit())
        r.appState.putBackfillBestHeader(100).commit() // no BackfillBestHeaderHash: stored before it was recorded
    )
    rig.nextRequest().from shouldBe BigInt(1)
    rig.cursor shouldBe BigInt(0)
    testKit.stop(rig.downloader)
  }

  "ChainDownloader with the parent-link-only check (ETH)" should "keep a datadir's stored headers without a recorded tip" taggedAs UnitTest in {
    val rig = new Rig(
      HeaderChainCheck.LinkOnly,
      target = BigInt(150),
      perRequest = 64,
      deferred = true,
      r =>
        fromGenesis.slice(1, 101).foreach(h => r.storage.blockchainWriter.storeBlockHeader(h).commit())
        r.appState.putBackfillBestHeader(100).commit()
    )
    rig.nextRequest().from shouldBe BigInt(101)
    testKit.stop(rig.downloader)
  }

  it should "store the linked prefix of a response with a broken link and accept any difficulty, as before" taggedAs UnitTest in {
    val rig = new Rig(HeaderChainCheck.LinkOnly, target = BigInt(256), perRequest = 64, deferred = true, _ => ())
    val first = rig.nextRequest()
    first.answer(run(first.from, first.max, at = Some(BigInt(20)), _.copy(difficulty = Difficulty(BigInt(1)))))

    // Blocks 1..19 link; the edited 20 has another hash, so 21 does not link to it and the run stops there.
    val again = rig.nextRequest()
    again.from shouldBe BigInt(21)
    rig.cursor shouldBe BigInt(20)
    rig.storage.blockchainReader.getBlockHeaderByNumber(20).map(_.difficulty.value) shouldBe Some(BigInt(1))
    rig.blacklist.added shouldBe Vector(first.peerId -> BlacklistReason.ErrorInBlockHeaders)
    testKit.stop(rig.downloader)
  }

  // ── Blacklisting: a header that fails validation is not a transient fault ─────────────────────────────────────────

  "ChainDownloader rejecting a header" should "blacklist the peer for 15 minutes in its own list and the shared one" taggedAs UnitTest in {
    val rig = new Rig(mordorCheck, target = BigInt(64), perRequest = 64, deferred = true, _ => ())
    val first = rig.nextRequest()
    first.answer(run(first.from, first.max, at = Some(BigInt(30)), _.copy(difficulty = Difficulty(BigInt(1)))))
    rig.nextRequest() // the range again, from the other peer

    rig.blacklist.added shouldBe Vector(first.peerId -> BlacklistReason.BlockHeaderValidationFailed)
    rig.blacklist.durations shouldBe Vector(15.minutes)
    rig.shared.added shouldBe Vector(first.peerId -> BlacklistReason.BlockHeaderValidationFailed)
    rig.shared.durations shouldBe Vector(15.minutes)
    testKit.stop(rig.downloader)
  }

  it should "keep a broken parent link in its own list, for the configured duration" taggedAs UnitTest in {
    val rig = new Rig(mordorCheck, target = BigInt(64), perRequest = 64, deferred = true, _ => ())
    val first = rig.nextRequest()
    first.answer(run(first.from, first.max, at = Some(BigInt(30)), _.copy(parentHash = fromGenesis(5).hash)))
    rig.nextRequest()

    rig.blacklist.added shouldBe Vector(first.peerId -> BlacklistReason.ErrorInBlockHeaders)
    rig.blacklist.durations shouldBe Vector(60.seconds)
    rig.shared.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "warn when every connected peer is blacklisted, so a stalled download is not silent" taggedAs UnitTest in {
    val logs = new SnapLogCapture
    try
      val rig = new Rig(
        mordorCheck,
        target = BigInt(64),
        perRequest = 64,
        deferred = true,
        r =>
          r.blacklist.add(peerA, 1.hour, BlacklistReason.BlockHeaderValidationFailed)
          r.blacklist.add(peerB, 1.hour, BlacklistReason.BlockHeaderValidationFailed)
      )
      logs.awaitLine("connected peer(s) are blacklisted") should include("[HEADER-CHECK]")
      rig.networkPeerManager.expectNoMessage(200.millis) // nothing to ask
      testKit.stop(rig.downloader)
    finally logs.close()
  }

  // ── Target: the run that reaches it ends at it, and records its hash ─────────────────────────────────────────────

  "ChainDownloader reaching its target" should "store nothing above it and record the target's hash" taggedAs UnitTest in {
    val rig = new Rig(mordorCheck, target = BigInt(64), perRequest = 64, deferred = true, _ => ())
    val first = rig.nextRequest()
    first.max shouldBe BigInt(64)
    first.answer(run(first.from, 80)) // more headers than were asked for
    eventually(rig.cursor shouldBe BigInt(64))
    rig.appState.getBackfillTargetHash() shouldBe Some(fromGenesis(64).hash.value)
    rig.storage.blockchainReader.getBlockHeaderByNumber(65) shouldBe None
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  // ── The recorded tip on start ─────────────────────────────────────────────────────────────────────────────────────

  /** What an earlier run of the download left: blocks 1..`upTo`, their weights, the cursor and (optionally) the tip. */
  private def downloaded(r: Rig, upTo: Int, tip: Option[ByteString]): Unit =
    val weights = fromGenesis.take(upTo + 1).scanLeft(BigInt(0))(_ + _.difficulty.value).tail
    fromGenesis.slice(1, upTo + 1).zip(weights.drop(1)).foreach { case (h, w) =>
      r.storage.blockchainWriter
        .storeBlockHeader(h)
        .and(r.storage.blockchainWriter.storeChainWeight(h.hash, ChainWeight.totalDifficultyOnly(w)))
        .commit()
    }
    val cursor = r.appState.putBackfillBestHeader(upTo)
    tip.fold(cursor)(h => cursor.and(r.appState.putBackfillBestHeaderHash(h))).commit()

  "ChainDownloader starting on a validated chain" should "put back a missing number-index entry at its recorded tip" taggedAs UnitTest in {
    val rig = new Rig(
      mordorCheck,
      target = BigInt(150),
      perRequest = 64,
      deferred = true,
      r =>
        downloaded(r, 100, Some(fromGenesis(100).hash.value))
        r.storage.storagesInstance.storages.blockNumberMappingStorage.remove(100).commit()
        r.storage.bestBlockIs(fromGenesis(99).hash, 99)
        r.storage.blockchainReader.getBlockHeaderByNumber(100) shouldBe None
    )
    rig.nextRequest().from shouldBe BigInt(101)
    rig.storage.blockchainReader.getBlockHeaderByNumber(100) shouldBe Some(fromGenesis(100))
    testKit.stop(rig.downloader)
  }

  it should "download again from genesis, with every cursor reset, when its recorded tip names no stored header" taggedAs UnitTest in {
    val rig = new Rig(
      mordorCheck,
      target = BigInt(150),
      perRequest = 64,
      deferred = true,
      r =>
        downloaded(r, 100, Some(ByteString(Array.fill(32)(0x33.toByte))))
        r.appState.putBackfillBestBody(40).and(r.appState.putBackfillBestReceipt(40)).commit()
    )
    rig.nextRequest().from shouldBe BigInt(1)
    rig.cursor shouldBe BigInt(0)
    rig.appState.getBackfillBestBody() shouldBe BigInt(0)
    rig.appState.getBackfillBestReceipt() shouldBe BigInt(0)
    testKit.stop(rig.downloader)
  }

  "ChainDownloader with the parent-link-only check (ETH)" should "leave the number index alone at its recorded tip" taggedAs UnitTest in {
    val rig = new Rig(
      HeaderChainCheck.LinkOnly,
      target = BigInt(150),
      perRequest = 64,
      deferred = true,
      r =>
        downloaded(r, 100, Some(fromGenesis(100).hash.value))
        r.storage.blockchainWriter.storeBlockHeader(fromGenesis(100).copy(stateRoot = otherRoot)).commit()
    )
    rig.nextRequest().from shouldBe BigInt(101)
    rig.storage.blockchainReader.getBlockHeaderByNumber(100).map(_.stateRoot) shouldBe Some(otherRoot)
    testKit.stop(rig.downloader)
  }

  "ChainDownloader completing" should "record the tip hash with the cursors it writes" taggedAs UnitTest in {
    val header1 = fromGenesis(1)
    val rig = new Rig(
      HeaderChainCheck.LinkOnly,
      target = BigInt(1),
      perRequest = 64,
      deferred = false,
      r =>
        r.storage.blockchainWriter
          .storeBlockHeader(header1)
          .and(r.storage.blockchainWriter.storeBlockBody(header1.hash, BlockBody.empty))
          .and(r.storage.blockchainWriter.storeReceipts(header1.hash, Nil))
          .commit()
        r.appState
          .putBackfillBestHeader(1)
          .and(r.appState.putBackfillBestBody(1))
          .and(r.appState.putBackfillBestReceipt(1))
          .commit()
        r.appState.getBackfillBestHeaderHash() shouldBe None
    )
    eventually(rig.appState.getBackfillBestHeaderHash() shouldBe Some(header1.hash.value))
    testKit.stop(rig.downloader)
  }

  // ── Post-merge chains (HeaderChainCheck.ProofOfStake), real Ephemery headers ───────────────────────────────────────

  private val ephemery: IndexedSeq[BlockHeader] = PosHeaderFixtures.ephemery165 // 0 (genesis, difficulty 1) .. 3

  private def ephemeryRig(storage: EphemBlockchainTestSetup = new EphemBlockchainTestSetup {}): Rig =
    new Rig(
      new HeaderChainCheck.ProofOfStake(PosHeaderFixtures.ephemery165Config, BigInt(0)),
      target = BigInt(3),
      perRequest = 3,
      deferred = true,
      _ => (),
      genesisHeader = ephemery.head,
      storage = storage
    )

  /** `headers` (consecutive) moved onto another chain from `parent`: another extra data, each on the one before. Every
    * post-merge rule still holds; the hashes are another chain's.
    */
  private def forkOf(parent: BlockHeader, headers: Seq[BlockHeader]): Seq[BlockHeader] =
    headers
      .scanLeft(parent)((prev, h) => h.copy(parentHash = prev.hash, extraData = ByteString("another chain")))
      .tail

  "ChainDownloader on a post-merge chain" should "store real headers on a difficulty-1 genesis, each weighing nothing" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = ephemeryRig()
    val req = rig.nextRequest()
    req.from shouldBe BigInt(1)
    req.answer(ephemery.slice(1, 4))
    eventually(rig.cursor shouldBe BigInt(3))
    rig.appState.getBackfillTargetHash() shouldBe Some(ephemery(3).hash.value)
    rig.storage.blockchainReader.getChainWeightByHash(ephemery(3).hash).map(_.totalDifficulty.value) shouldBe
      Some(BigInt(1))
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "reject a response with a proof-of-work header after a proof-of-stake parent, storing none of it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = ephemeryRig()
    val first = rig.nextRequest()
    val headers = ephemery.slice(1, 4)
    first.answer(headers.updated(1, headers(1).copy(difficulty = Difficulty(BigInt(1)))))

    val again = rig.nextRequest()
    again.from shouldBe BigInt(1)
    again.peerId should not be first.peerId
    rig.blacklist.added shouldBe Vector(first.peerId -> BlacklistReason.BlockHeaderValidationFailed)
    rig.shared.added shouldBe Vector(first.peerId -> BlacklistReason.BlockHeaderValidationFailed)
    rig.cursor shouldBe BigInt(0)
    rig.storage.blockchainReader.getBlockHeaderByNumber(1) shouldBe None
    testKit.stop(rig.downloader)
  }

  // ── Rewind (a pivot the consensus layer chose, which the stored chain does not reach) ─────────────────────────────

  "ChainDownloader asked to rewind" should "discard the headers above the fork point in one write, reply, and fetch them again" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = ephemeryRig()
    rig.nextRequest().answer(ephemery.slice(1, 4))
    eventually(rig.cursor shouldBe BigInt(3))
    rig.appState.putBackfillBestBody(3).and(rig.appState.putBackfillBestReceipt(2)).commit()
    // Another writer named another header at the fork point's height.
    rig.storage.blockchainWriter.storeBlockHeader(ephemery(1).copy(extraData = ByteString("other"))).commit()
    val replies = createTestProbe[ChainDownloader.Rewound]()

    rig.downloader ! ChainDownloader.RewindTo(ephemery(1), replies.ref)

    replies.expectMessage(ChainDownloader.Rewound(BigInt(1)))
    rig.cursor shouldBe BigInt(1)
    rig.storage.blockchainReader.getBlockHeaderByNumber(1) shouldBe Some(ephemery(1)) // put back in the same write
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(ephemery(1).hash.value)
    rig.appState.getBackfillTargetHash() shouldBe None // it named the discarded header 3
    rig.appState.getBackfillBestBody() shouldBe BigInt(1)
    rig.appState.getBackfillBestReceipt() shouldBe BigInt(1)

    val again = rig.nextRequest()
    again.from shouldBe BigInt(2)
    again.answer(ephemery.slice(2, 4))
    eventually(rig.cursor shouldBe BigInt(3))
    rig.appState.getBackfillTargetHash() shouldBe Some(ephemery(3).hash.value)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "resume from the fork point after a restart, though the number index still names the discarded headers" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = ephemeryRig()
    val discarded = forkOf(ephemery(1), ephemery.slice(2, 4))
    rig.nextRequest().answer(ephemery(1) +: discarded)
    eventually(rig.cursor shouldBe BigInt(3))
    val replies = createTestProbe[ChainDownloader.Rewound]()
    rig.downloader ! ChainDownloader.RewindTo(ephemery(1), replies.ref)
    replies.expectMessage(ChainDownloader.Rewound(BigInt(1)))
    testKit.stop(rig.downloader)
    rig.storage.blockchainReader.getBlockHeaderByNumber(3) shouldBe Some(discarded.last) // stale

    val restarted = ephemeryRig(rig.storage)
    val req = restarted.nextRequest()
    req.from shouldBe BigInt(2)
    req.answer(ephemery.slice(2, 4))
    eventually(restarted.cursor shouldBe BigInt(3))
    restarted.appState.getBackfillBestHeaderHash() shouldBe Some(ephemery(3).hash.value)
    restarted.storage.blockchainReader.getBlockHeaderByNumber(3) shouldBe Some(ephemery(3))
    restarted.blacklist.added shouldBe empty
    testKit.stop(restarted.downloader)
  }

  it should "rewind to genesis and weigh the headers fetched again from the genesis weight" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = ephemeryRig()
    rig.nextRequest().answer(forkOf(ephemery.head, ephemery.slice(1, 4)))
    eventually(rig.cursor shouldBe BigInt(3))
    val replies = createTestProbe[ChainDownloader.Rewound]()

    rig.downloader ! ChainDownloader.RewindTo(ephemery.head, replies.ref)
    // The peers are asked where the chains part first (B-1231): right above genesis.
    (1 to 2).foreach { _ =>
      val vote = rig.nextRequest()
      (vote.from, vote.max) shouldBe (BigInt(1), BigInt(1))
      vote.answer(ephemery.slice(1, 2))
    }

    replies.expectMessage(ChainDownloader.Rewound(BigInt(0)))
    rig.cursor shouldBe BigInt(0)
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(ephemery.head.hash.value)
    val again = rig.nextRequest()
    again.from shouldBe BigInt(1)
    again.answer(ephemery.slice(1, 4))
    eventually(rig.cursor shouldBe BigInt(3))
    // Genesis weighs its difficulty (1); proof-of-stake headers add nothing.
    rig.storage.blockchainReader.getChainWeightByHash(ephemery(3).hash).map(_.totalDifficulty.value) shouldBe
      Some(BigInt(1))
    rig.storage.blockchainReader.getChainWeightByHash(ephemery.head.hash).map(_.totalDifficulty.value) shouldBe
      Some(BigInt(1))
    testKit.stop(rig.downloader)
  }

  it should "leave a download at or below the fork point as it is, and still reply" taggedAs UnitTest in {
    val rig = ephemeryRig()
    rig.nextRequest().answer(ephemery.slice(1, 4))
    eventually(rig.cursor shouldBe BigInt(3))
    val replies = createTestProbe[ChainDownloader.Rewound]()

    rig.downloader ! ChainDownloader.RewindTo(ephemery(3), replies.ref)

    replies.expectMessage(ChainDownloader.Rewound(BigInt(3)))
    rig.cursor shouldBe BigInt(3)
    rig.appState.getBackfillTargetHash() shouldBe Some(ephemery(3).hash.value)
    testKit.stop(rig.downloader)
  }

  // ── A tip that is not canonical (B-1166) ───────────────────────────────────────────────────────────────────────────

  private val unsealed = ByteString(Array.fill(8)(0x00.toByte))

  /** Block import's header rules, with a seal that any nonce but [[unsealed]] satisfies: a fork can then be made here,
    * where Ethash would have to be mined for it.
    */
  private object EasySeal extends BlockHeaderValidatorSkeleton:
    protected def validateEvenMore(
        header: BlockHeader
    )(implicit config: BlockchainConfig): Either[BlockHeaderError, BlockHeaderValid] =
      if header.nonce == unsealed then Left(BlockHeaderError.HeaderPoWError) else Right(BlockHeaderValid)

  private def weighed: HeaderChainCheck = weighedBy(EasySeal)

  private def weighedBy(validator: BlockHeaderValidatorSkeleton): HeaderChainCheck =
    new HeaderChainCheck.Validated(validator, mordorConfig, sealSampleWindow = 16, random = _ => 0)

  /** [[EasySeal]], recording the blocks whose seal was checked. */
  final private class CountingSeal extends BlockHeaderValidatorSkeleton:
    val checked = new java.util.concurrent.ConcurrentLinkedQueue[BigInt]
    protected def validateEvenMore(
        header: BlockHeader
    )(implicit config: BlockchainConfig): Either[BlockHeaderError, BlockHeaderValid] =
      checked.add(header.number.value)
      Right(BlockHeaderValid)

  /** Blocks `above + 1` to `to` of another chain, which parts from the real one above block `above`: the same
    * difficulties, so that the longer of two chains is the heavier.
    */
  private def fork(above: Int, to: Int, name: String = "fork"): IndexedSeq[BlockHeader] =
    fromGenesis
      .slice(above + 1, to + 1)
      .scanLeft(fromGenesis(above))((prev, h) => h.copy(parentHash = prev.hash, extraData = ByteString(name)))
      .tail

  private def real(from: Int, to: Int): IndexedSeq[BlockHeader] = fromGenesis.slice(from, to + 1)

  /** A download whose tip is block `to` of a fork that parts from the real chain above block `above`. */
  private def onAFork(
      above: Int,
      to: Int,
      target: BigInt = BigInt(256),
      nowMs: () => Long = () => System.currentTimeMillis(),
      concurrency: Int = 1
  ): Rig =
    val rig =
      new Rig(weighed, target, perRequest = 64, deferred = true, _ => (), nowMs = nowMs, concurrency = concurrency)
    rig.nextRequest().answer(real(1, above) ++ fork(above, to))
    eventually(rig.cursor shouldBe BigInt(to))
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(fork(above, to).last.hash.value)
    rig

  private def holdsTheRealChainTo(rig: Rig, to: Int): Unit =
    eventually(rig.cursor shouldBe BigInt(to))
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(fromGenesis(to).hash.value)
    (1 to to).foreach(n => rig.storage.blockchainReader.getBlockHeaderByNumber(n) shouldBe Some(fromGenesis(n)))
    rig.storage.blockchainReader.getChainWeightByHash(fromGenesis(to).hash).map(_.totalDifficulty.value) shouldBe
      Some(real(0, to).map(_.difficulty.value).sum)

  "ChainDownloader whose tip is a sealed header that is not canonical" should "replace it from one honest peer, and blame nobody" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = onAFork(above = 63, to = 64)
    val honest = rig.nextRequest()
    honest.from shouldBe BigInt(65)
    honest.answer(real(65, 128)) // does not follow the uncle

    val probe = rig.nextRequest()
    probe.peerId shouldBe honest.peerId
    probe.from shouldBe BigInt(49) // 16 below the tip
    probe.answer(real(49, 112))

    holdsTheRealChainTo(rig, 112)
    rig.blacklist.added shouldBe empty
    rig.shared.added shouldBe empty
    rig.nextRequest().from shouldBe BigInt(113)
    testKit.stop(rig.downloader)
  }

  it should "recover when it restarts from that tip" taggedAs (UnitTest, ConsensusTest) in {
    val before = onAFork(above = 63, to = 64)
    testKit.stop(before.downloader)
    val rig =
      new Rig(weighed, BigInt(256), perRequest = 64, deferred = true, _ => (), storage = before.storage)
    val honest = rig.nextRequest()
    honest.from shouldBe BigInt(65)
    honest.answer(real(65, 128))
    rig.nextRequest().answer(real(49, 112))
    holdsTheRealChainTo(rig, 112)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "find a fork further down than its first request, and weigh more than one response" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = onAFork(above = 23, to = 64)
    rig.nextRequest().answer(real(65, 128))

    val near = rig.nextRequest()
    near.from shouldBe BigInt(49)
    near.answer(real(49, 112)) // the two chains part further down
    val deeper = rig.nextRequest()
    deeper.peerId shouldBe near.peerId
    deeper.from shouldBe BigInt(1)
    deeper.answer(real(1, 64)) // as heavy as the stored chain, and there is more
    rig.cursor shouldBe BigInt(64)
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(fork(23, 64).last.hash.value)
    val more = rig.nextRequest()
    more.from shouldBe BigInt(65)
    more.answer(real(65, 128))

    holdsTheRealChainTo(rig, 128)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "not blame, nor ask again meanwhile, the other peers whose headers do not follow it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = new Rig(weighed, BigInt(256), perRequest = 64, deferred = true, _ => (), concurrency = 2)
    // both peers are asked at once: the first range, and the one above it
    val (first, second) =
      val both = Seq(rig.nextRequest(), rig.nextRequest()).sortBy(_.from)
      (both(0), both(1))
    second.from shouldBe BigInt(65)
    first.answer(real(1, 63) ++ fork(63, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val above = rig.nextRequest() // the first peer again, for the range above the second's
    above.peerId shouldBe first.peerId
    above.from shouldBe BigInt(129)
    second.answer(real(65, 128))
    val probe = rig.nextRequest()
    probe.peerId shouldBe second.peerId
    probe.from shouldBe BigInt(49)
    above.answer(real(129, 192)) // held: it begins above the cursor
    val again = rig.nextRequest()
    again.peerId shouldBe first.peerId
    again.from shouldBe BigInt(65)
    again.answer(real(65, 128)) // the first peer is on the real chain by now

    rig.networkPeerManager.expectNoMessage(500.millis)
    rig.blacklist.added shouldBe empty
    probe.answer(real(49, 112))
    holdsTheRealChainTo(rig, 112)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  /** A download on a fork that ends at block 64, with both peers' headers from block 65 on not following it: a probe of
    * the second peer's chain is in flight, and the first waits for its turn.
    */
  private def bothUnlinked(nowMs: () => Long = () => System.currentTimeMillis()): (Rig, Rig#HeaderRequest, PeerId) =
    val rig =
      new Rig(weighed, BigInt(256), perRequest = 64, deferred = true, _ => (), nowMs = nowMs, concurrency = 2)
    val both = Seq(rig.nextRequest(), rig.nextRequest()).sortBy(_.from)
    both(0).answer(real(1, 63) ++ fork(63, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val above = rig.nextRequest()
    both(1).answer(real(65, 128))
    val probe = rig.nextRequest()
    above.answer(real(129, 192))
    rig.nextRequest().answer(real(65, 128))
    (rig, probe, above.peerId)

  it should "ask each such peer in turn, so that one that lies holds up only itself" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val (rig, liar, waiting) = bothUnlinked()
    liar.answer(fork(40, 112, "liar").drop(8)) // joins nothing yet
    val deeper = rig.nextRequest() // asked longest ago: the other turned up after its first request
    deeper.peerId shouldBe liar.peerId
    deeper.from shouldBe BigInt(1)
    deeper.answer(real(1, 40) ++ fork(40, 64, "liar")) // and it could go on for long
    val turn = rig.nextRequest()
    turn.peerId shouldBe waiting
    turn.from shouldBe BigInt(49)
    turn.answer(real(49, 112))
    holdsTheRealChainTo(rig, 112)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "pass over a peer that takes too long over its answers, and no other for having waited" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val clock = new java.util.concurrent.atomic.AtomicLong(1_763_300_000_000L)
    val (rig, slow, waiting) = bothUnlinked(() => clock.get())
    clock.addAndGet(HeaderForkProbe.JoinLimitMs)
    slow.answer(fork(40, 112, "slow").drop(8))
    val turn = rig.nextRequest()
    turn.peerId shouldBe waiting
    turn.answer(real(49, 112))
    holdsTheRealChainTo(rig, 112)
    rig.nextRequest().peerId shouldBe waiting
    rig.networkPeerManager.expectNoMessage(500.millis) // there is a free slot, and the slow peer is not asked
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "give the next peer its turn when one has no more to show" taggedAs (UnitTest, ConsensusTest) in {
    val (rig, probe, waiting) = bothUnlinked()
    probe.answer(Nil)
    val turn = rig.nextRequest()
    turn.peerId shouldBe waiting
    turn.from shouldBe BigInt(49)
    turn.answer(real(49, 112))
    holdsTheRealChainTo(rig, 112)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "not replace a header once bodies and receipts are released" taggedAs (UnitTest, ConsensusTest) in {
    val rig = onAFork(above = 63, to = 64)
    rig.nextRequest().answer(real(65, 128))
    val probe = rig.nextRequest()
    rig.downloader ! ChainDownloader.ReleaseBodiesAndReceipts // the hand-off: the header chain is the pivot's now
    probe.answer(real(49, 112))
    rig.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](15.seconds) // it goes on
    rig.cursor shouldBe BigInt(64)
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(fork(63, 64).last.hash.value)
    testKit.stop(rig.downloader)
  }

  "ChainDownloader comparing a peer's chain with its own" should "ask on where the peer sends fewer headers than it was asked for" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = onAFork(above = 23, to = 64)
    rig.nextRequest().answer(real(65, 90))
    rig.nextRequest().answer(real(49, 74))
    val deeper = rig.nextRequest()
    deeper.from shouldBe BigInt(1)
    deeper.answer(real(1, 26))
    val more = rig.nextRequest()
    more.from shouldBe BigInt(27)
    more.answer(real(27, 52))
    val last = rig.nextRequest()
    last.from shouldBe BigInt(53)
    last.answer(real(53, 78))
    holdsTheRealChainTo(rig, 78)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "not check the seals of headers it holds already, however few a peer sends at a time" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val seals = new CountingSeal
    val rig = new Rig(weighedBy(seals), BigInt(256), perRequest = 64, deferred = true, _ => ())
    rig.nextRequest().answer(real(1, 63) ++ fork(63, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    rig.nextRequest().answer(real(65, 128))
    val joining = rig.nextRequest()
    joining.from shouldBe BigInt(49)
    seals.checked.clear()
    joining.answer(real(49, 52))
    val shared = rig.nextRequest()
    shared.from shouldBe BigInt(53)
    shared.answer(real(53, 60))
    val own = rig.nextRequest()
    own.from shouldBe BigInt(61)
    import scala.jdk.CollectionConverters.*
    seals.checked.asScala.toSeq shouldBe empty
    own.answer(real(61, 124))
    holdsTheRealChainTo(rig, 124)
    seals.checked.asScala.min shouldBe BigInt(64) // the peer's own headers, and all that decide
    testKit.stop(rig.downloader)
  }

  it should "begin again, and blame nobody, when the peer reorganises meanwhile" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = onAFork(above = 23, to = 64)
    rig.nextRequest().answer(real(65, 128))
    rig.nextRequest().answer(real(49, 112))
    rig.nextRequest().answer(real(1, 30) ++ fork(30, 50, "before")) // the peer's chain so far
    val more = rig.nextRequest()
    more.from shouldBe BigInt(51)
    more.answer(real(51, 114)) // and now
    val again = rig.nextRequest()
    again.peerId shouldBe more.peerId
    again.from shouldBe BigInt(49)
    again.answer(real(49, 112))
    rig.nextRequest().answer(real(1, 64))
    rig.nextRequest().answer(real(65, 128))
    holdsTheRealChainTo(rig, 128)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "keep its own against one with no more proof of work, and leave that peer alone" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = new Rig(weighed, BigInt(256), perRequest = 64, deferred = true, _ => ())
    rig.nextRequest().answer(real(1, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val other = rig.nextRequest()
    other.answer(fork(59, 65).drop(5))
    val probe = rig.nextRequest()
    probe.from shouldBe BigInt(49)
    probe.answer(real(49, 59) ++ fork(59, 64)) // as heavy as the stored chain
    val more = rig.nextRequest()
    more.peerId shouldBe other.peerId
    more.from shouldBe BigInt(65)
    more.answer(Nil) // and no more

    val next = rig.nextRequest()
    next.peerId should not be other.peerId
    next.from shouldBe BigInt(65)
    next.answer(real(65, 128))
    holdsTheRealChainTo(rig, 128)
    rig.blacklist.added shouldBe empty // it follows another chain, honestly
    testKit.stop(rig.downloader)
  }

  it should "reject a longer chain with one bad seal in what decides, and keep its own" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = new Rig(weighed, BigInt(256), perRequest = 64, deferred = true, _ => ())
    rig.nextRequest().answer(real(1, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val forger = rig.nextRequest()
    forger.answer(fork(59, 65).drop(5))
    // block 62 has no seal, at a place the sample does not look at (the first of each 16, and the last)
    val headers = fork(59, 61)
    val forged = (62 to 80).scanLeft(headers.last) { (prev, n) =>
      val header = fromGenesis(n).copy(parentHash = prev.hash)
      if n == 62 then header.copy(nonce = unsealed) else header
    }
    rig.nextRequest().answer(real(49, 59) ++ headers ++ forged.tail)

    val next = rig.nextRequest()
    next.peerId should not be forger.peerId
    next.from shouldBe BigInt(65)
    rig.blacklist.added shouldBe Vector(forger.peerId -> BlacklistReason.BlockHeaderValidationFailed)
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(fromGenesis(64).hash.value)
    testKit.stop(rig.downloader)
  }

  it should "not begin over headers that end in no seal: their peer is at fault" taggedAs (UnitTest, ConsensusTest) in {
    val rig = new Rig(weighed, BigInt(256), perRequest = 64, deferred = true, _ => ())
    rig.nextRequest().answer(real(1, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val forger = rig.nextRequest()
    forger.answer(fork(59, 65).drop(5).map(_.copy(nonce = unsealed)))
    val next = rig.nextRequest()
    next.from shouldBe BigInt(65)
    next.peerId should not be forger.peerId
    rig.blacklist.added shouldBe Vector(forger.peerId -> BlacklistReason.ErrorInBlockHeaders)
    testKit.stop(rig.downloader)
  }

  // ── A tip most peers do not hold, where headers carry no seal (B-1231) ────────────────────────────────────────────

  /** A chain whose pivot the consensus layer chose, before its terminal total difficulty: numbers and links are all
    * that is checked, so anyone can make a header.
    */
  private def voted: HeaderChainCheck = new HeaderChainCheck.ProofOfStake(mordorConfig, BigInt(10).pow(30))

  private def votedRig(
      target: Int = 256,
      storage: EphemBlockchainTestSetup = new EphemBlockchainTestSetup {},
      nowMs: () => Long = () => 1_763_300_000_000L, // no round runs out of time
      connected: Boolean = true,
      peers: Seq[PeerId] = Seq(peerA, peerB, peerC)
  ): Rig =
    new Rig(
      voted,
      BigInt(target),
      perRequest = 64,
      deferred = true,
      _ => (),
      storage = storage,
      nowMs = nowMs,
      peers = peers,
      connected = connected
    )

  /** Answers every vote with the header the peer holds, and every range from block `beyond` on with the real headers,
    * until a request for a lower range comes, which is returned.
    */
  @scala.annotation.tailrec
  private def answerVotes(rig: Rig, beyond: Int)(holds: (PeerId, Int) => Option[BlockHeader]): Rig#HeaderRequest =
    val request = rig.nextRequest()
    if request.max == 1 then
      request.answer(holds(request.peerId, request.from.toInt).toList)
      answerVotes(rig, beyond)(holds)
    else if request.from >= beyond then
      request.answer(real(request.from.toInt, request.from.toInt + 63))
      answerVotes(rig, beyond)(holds)
    else request

  /** What a peer on a fork from block `above` to block `to` holds. */
  private def onFork(above: Int, to: Int): Int => Option[BlockHeader] =
    val forged = fork(above, to)
    height => if height > above then forged.lift(height - above - 1) else Some(fromGenesis(height))

  "ChainDownloader whose tip no other peer holds" should "go back to where the peers' chain leaves it, and blame nobody" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = votedRig()
    val first = rig.nextRequest()
    first.answer(real(1, 60) ++ fork(60, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val second = rig.nextRequest()
    second.peerId should not be first.peerId
    second.answer(real(65, 128))

    val forger = onFork(60, 64)
    val again = answerVotes(rig, beyond = 65) { (peer, height) =>
      if peer == first.peerId then forger(height) else Some(fromGenesis(height))
    }
    again.from shouldBe BigInt(61)
    again.peerId should not be first.peerId // it served the first header that went
    rig.cursor shouldBe BigInt(60)
    again.answer(real(61, 124))
    eventually(rig.cursor shouldBe BigInt(124))
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(fromGenesis(124).hash.value)
    (1 to 124).foreach(n => rig.storage.blockchainReader.getBlockHeaderByNumber(n) shouldBe Some(fromGenesis(n)))
    rig.nextRequest().peerId should not be first.peerId
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "do so after a restart from that tip" taggedAs (UnitTest, ConsensusTest) in {
    val before = votedRig()
    before.nextRequest().answer(real(1, 60) ++ fork(60, 64))
    eventually(before.cursor shouldBe BigInt(64))
    testKit.stop(before.downloader)

    val rig = votedRig(storage = before.storage)
    val again = answerVotes(rig, beyond = 65)((_, height) => Some(fromGenesis(height)))
    again.from shouldBe BigInt(61)
    again.answer(real(61, 124))
    eventually(rig.cursor shouldBe BigInt(124))
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "keep its tip when most peers hold it, and leave alone the peer that does not follow it" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = votedRig()
    rig.nextRequest().answer(real(1, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val liar = rig.nextRequest()
    val forged = onFork(50, 128)
    liar.answer((65 to 128).flatMap(forged(_)))
    var votes = 0
    while rig.cursor == BigInt(64) do
      val request = rig.nextRequest()
      if request.max == 1 then
        request.from shouldBe BigInt(64)
        votes += 1
        request.answer((if request.peerId == liar.peerId then forged(64) else Some(fromGenesis(64))).toList)
      else
        request.peerId should not be liar.peerId
        request.answer(real(65, 128))
        eventually(rig.cursor shouldBe BigInt(128))
    votes should be <= 3
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(fromGenesis(128).hash.value)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "keep its tip on a tie, and blame nobody" taggedAs (UnitTest, ConsensusTest) in {
    val rig = ephemeryRig()
    val first = rig.nextRequest()
    val forged = forkOf(ephemery(1), ephemery.slice(2, 3))
    first.answer(ephemery(1) +: forged)
    eventually(rig.cursor shouldBe BigInt(2))
    val other = rig.nextRequest()
    other.peerId should not be first.peerId
    other.answer(ephemery.slice(3, 4))
    val next = Seq.fill(3) {
      val request = rig.nextRequest()
      if request.from == BigInt(2) then
        request.answer(if request.peerId == first.peerId then forged else ephemery.slice(2, 3))
      request
    }
    next.map(_.from).toSet shouldBe Set(BigInt(2), BigInt(3))
    rig.cursor shouldBe BigInt(2)
    rig.appState.getBackfillBestHeaderHash() shouldBe Some(forged.last.hash.value)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "still blame a peer whose response is no chain" taggedAs (UnitTest, ConsensusTest) in {
    val rig = votedRig()
    rig.nextRequest().answer(real(1, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val broken = rig.nextRequest()
    broken.answer(fork(60, 128).drop(4).patch(10, real(75, 128), 54))
    eventually(rig.blacklist.added shouldBe Vector(broken.peerId -> BlacklistReason.ErrorInBlockHeaders))
    testKit.stop(rig.downloader)
  }

  it should "find where the chains part when it is asked to go back to genesis, more than once" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val clock = new java.util.concurrent.atomic.AtomicLong(1_763_300_000_000L)
    val rig = votedRig(target = 64, nowMs = () => clock.get())
    rig.nextRequest().answer(real(1, 60) ++ fork(60, 64)) // the last range: nobody's headers come after it
    eventually(rig.cursor shouldBe BigInt(64))
    val replies = createTestProbe[ChainDownloader.Rewound]()
    (1 to 3).foreach { _ =>
      clock.addAndGet(11.minutes.toMillis) // whoever was passed over is asked again
      rig.downloader ! ChainDownloader.RewindTo(genesis, replies.ref)
      val again = answerVotes(rig, beyond = 65) { (_, height) =>
        height should be < 64 // the tip is known to be wrong
        Some(fromGenesis(height))
      }
      replies.expectMessage(ChainDownloader.Rewound(BigInt(60)))
      again.from shouldBe BigInt(61)
      again.answer(fork(60, 64))
      eventually(rig.cursor shouldBe BigInt(64))
    }

    rig.downloader ! ChainDownloader.RewindTo(genesis, replies.ref)
    replies.expectMessage(ChainDownloader.Rewound(BigInt(0)))
    rig.cursor shouldBe BigInt(0)
    testKit.stop(rig.downloader)
  }

  it should "not go back to genesis because no peer is connected yet" taggedAs (UnitTest, ConsensusTest) in {
    val before = votedRig(target = 64)
    before.nextRequest().answer(real(1, 60) ++ fork(60, 64))
    eventually(before.cursor shouldBe BigInt(64))
    testKit.stop(before.downloader)

    val rig = votedRig(target = 64, storage = before.storage, connected = false)
    val replies = createTestProbe[ChainDownloader.Rewound]()
    rig.downloader ! ChainDownloader.RewindTo(genesis, replies.ref)
    rig.downloader ! ChainDownloader.BoostConcurrency(1) // dispatch
    val progress = createTestProbe[ChainDownloader.Progress]()
    rig.downloader ! ChainDownloader.GetProgress(progress.ref)
    progress.receiveMessage() // the messages before it are handled
    replies.expectNoMessage(0.millis)
    rig.cursor shouldBe BigInt(64)

    rig.peersArrive()
    rig.downloader ! ChainDownloader.BoostConcurrency(1)
    answerVotes(rig, beyond = 65)((_, height) => Some(fromGenesis(height))).from shouldBe BigInt(61)
    replies.expectMessage(ChainDownloader.Rewound(BigInt(60)))
    testKit.stop(rig.downloader)
  }

  it should "ask the only peer connected, and go on with it" taggedAs (UnitTest, ConsensusTest) in {
    val rig = votedRig(target = 64, peers = Seq(peerA))
    rig.nextRequest().answer(real(1, 60) ++ fork(60, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val replies = createTestProbe[ChainDownloader.Rewound]()
    rig.downloader ! ChainDownloader.RewindTo(genesis, replies.ref)
    val again = answerVotes(rig, beyond = 65)((_, height) => Some(fromGenesis(height)))
    replies.expectMessage(ChainDownloader.Rewound(BigInt(60)))
    (again.peerId, again.from) shouldBe (peerA, BigInt(61)) // nobody else can be asked
    again.answer(real(61, 64))
    eventually(rig.appState.getBackfillBestHeaderHash() shouldBe Some(fromGenesis(64).hash.value))
    testKit.stop(rig.downloader)
  }

  it should "ask again later, and not go back to genesis, when too few peers answer" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val clock = new java.util.concurrent.atomic.AtomicLong(1_763_300_000_000L)
    val rig = votedRig(target = 64, nowMs = () => clock.get())
    rig.nextRequest().answer(real(1, 60) ++ fork(60, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val replies = createTestProbe[ChainDownloader.Rewound]()
    rig.downloader ! ChainDownloader.RewindTo(genesis, replies.ref)
    val asked = Seq.fill(6) {
      val vote = rig.nextRequest()
      vote.answer(Nil)
      vote.from
    }
    asked.toSet shouldBe Set(BigInt(48), BigInt(32))
    val progress = createTestProbe[ChainDownloader.Progress]()
    rig.downloader ! ChainDownloader.GetProgress(progress.ref)
    progress.receiveMessage()
    replies.expectNoMessage(0.millis)
    rig.cursor shouldBe BigInt(64)

    // The wait begins when the last answer reaches the downloader, which this test does not see: time goes on until it
    // asks again.
    eventually {
      clock.addAndGet(11_000)
      rig.downloader ! ChainDownloader.BoostConcurrency(1)
      rig.networkPeerManager.msgAvailable shouldBe true
    }
    answerVotes(rig, beyond = 65)((_, height) => Some(fromGenesis(height))).from shouldBe BigInt(61)
    replies.expectMessage(ChainDownloader.Rewound(BigInt(60)))
    testKit.stop(rig.downloader)
  }

  it should "pass over the peers that served headers a pinned pivot shows wrong, but not all of them" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = votedRig(target = 64)
    rig.nextRequest().answer(real(1, 60))
    eventually(rig.cursor shouldBe BigInt(60))
    val replies = createTestProbe[ChainDownloader.Rewound]()
    val servers = (1 to 3).map { _ =>
      val request = rig.nextRequest()
      (request.from, request.max) shouldBe (BigInt(61), BigInt(4))
      request.answer(fork(60, 64))
      eventually(rig.cursor shouldBe BigInt(64))
      rig.downloader ! ChainDownloader.RewindTo(fromGenesis(60), replies.ref)
      replies.expectMessage(ChainDownloader.Rewound(BigInt(60)))
      request.peerId
    }
    servers.toSet shouldBe Set(peerA, peerB, peerC)
    rig.nextRequest().from shouldBe BigInt(61) // all of them are passed over: one is asked all the same
    testKit.stop(rig.downloader)
  }

  "ChainDownloader where headers carry no seal" should "ask the peers for headers in turn" taggedAs UnitTest in {
    val rig = votedRig()
    val asked = (0 to 2).map { i =>
      val request = rig.nextRequest()
      request.answer(real(i * 64 + 1, i * 64 + 64))
      request.peerId
    }
    asked.toSet shouldBe Set(peerA, peerB, peerC)
    testKit.stop(rig.downloader)
  }

  // SNAP finalisation asks, before it moves the pivot to the downloaded header (the target is the pivot)

  private def checkTheTargetOf(rig: Rig): TypedTestProbe[ChainDownloader.TargetChecked] =
    val answers = createTestProbe[ChainDownloader.TargetChecked]()
    rig.downloader ! ChainDownloader.CheckTarget(answers.ref)
    rig.downloader ! ChainDownloader.BoostConcurrency(1) // dispatch now
    answers

  "ChainDownloader asked to check its target" should "replace an uncle there with the heavier chain's header" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = onAFork(above = 63, to = 64, target = BigInt(64))
    val answers = checkTheTargetOf(rig)
    val probe = rig.nextRequest()
    probe.from shouldBe BigInt(49)
    probe.answer(real(49, 112))
    answers.expectMessage(ChainDownloader.TargetChecked(decided = true))
    holdsTheRealChainTo(rig, 64)
    rig.appState.getBackfillTargetHash() shouldBe Some(fromGenesis(64).hash.value)
    rig.storage.blockchainReader.getBlockHeaderByNumber(65) shouldBe None // nothing above the target is stored
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "keep the header there that a peer's chain goes on from" taggedAs (UnitTest, ConsensusTest) in {
    val rig = new Rig(weighed, BigInt(64), perRequest = 64, deferred = true, _ => ())
    rig.nextRequest().answer(real(1, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val answers = checkTheTargetOf(rig)
    rig.nextRequest().answer(real(49, 80)) // 16 sealed blocks on it
    answers.expectMessage(ChainDownloader.TargetChecked(decided = true))
    holdsTheRealChainTo(rig, 64)
    testKit.stop(rig.downloader)
  }

  it should "conclude nothing from a chain too short to tell, ask the others, and say so in the end" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val clock = new java.util.concurrent.atomic.AtomicLong(1_763_300_000_000L)
    val rig = new Rig(weighed, BigInt(64), perRequest = 64, deferred = true, _ => (), nowMs = () => clock.get())
    rig.nextRequest().answer(real(1, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val answers = checkTheTargetOf(rig)
    val first = rig.nextRequest()
    first.answer(real(49, 63) ++ fork(63, 79)) // heavier than the stored chain, and one block short
    val second = rig.nextRequest()
    second.peerId should not be first.peerId
    second.from shouldBe BigInt(49)
    second.answer(real(49, 63) ++ fork(63, 79))
    val more = Seq.fill(2) {
      val request = rig.nextRequest()
      request.from shouldBe BigInt(80)
      request.answer(Nil)
      request.peerId
    }
    more.toSet shouldBe Set(first.peerId, second.peerId)
    answers.expectNoMessage(500.millis)
    clock.addAndGet(ChainDownloader.TargetCheckLimit.toMillis)
    answers.expectMessage(5.seconds, ChainDownloader.TargetChecked(decided = false))
    holdsTheRealChainTo(rig, 64)
    rig.blacklist.added shouldBe empty
    testKit.stop(rig.downloader)
  }

  it should "answer when its time is over, though a peer still owes an answer" taggedAs (UnitTest, ConsensusTest) in {
    val clock = new java.util.concurrent.atomic.AtomicLong(1_763_300_000_000L)
    val rig = new Rig(weighed, BigInt(64), perRequest = 64, deferred = true, _ => (), nowMs = () => clock.get())
    rig.nextRequest().answer(real(1, 64))
    eventually(rig.cursor shouldBe BigInt(64))
    val answers = checkTheTargetOf(rig)
    val late = rig.nextRequest()
    clock.addAndGet(ChainDownloader.TargetCheckLimit.toMillis)
    answers.expectMessage(5.seconds, ChainDownloader.TargetChecked(decided = false))
    late.answer(real(49, 80))
    answers.expectNoMessage(500.millis)
    holdsTheRealChainTo(rig, 64)
    testKit.stop(rig.downloader)
  }

  it should "check a target below its tip, as after a restart with a lower pivot" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val before = onAFork(above = 60, to = 64)
    testKit.stop(before.downloader)
    val rig =
      new Rig(weighed, BigInt(62), perRequest = 64, deferred = true, _ => (), storage = before.storage)
    val answers = checkTheTargetOf(rig)
    val probe = rig.nextRequest()
    probe.from shouldBe BigInt(49)
    probe.answer(real(49, 112))
    answers.expectMessage(5.seconds, ChainDownloader.TargetChecked(decided = true))
    holdsTheRealChainTo(rig, 62)
    testKit.stop(rig.downloader)
  }

  it should "not go back to a chain no heavier than what the last one was judged by" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val rig = onAFork(above = 63, to = 64, target = BigInt(64))
    val answers = checkTheTargetOf(rig)
    rig.nextRequest().answer(real(49, 80)) // 16 blocks above the target, of which none is stored
    answers.expectMessage(ChainDownloader.TargetChecked(decided = true))
    holdsTheRealChainTo(rig, 64)

    val again = checkTheTargetOf(rig)
    val first = rig.nextRequest()
    first.answer(real(49, 63) ++ fork(63, 80)) // heavier than what is stored, and as heavy as what was seen
    rig.nextRequest().answer(Nil) // the other peer
    val more = rig.nextRequest() // it decided nothing
    more.peerId shouldBe first.peerId
    more.from shouldBe BigInt(81)
    again.expectNoMessage(200.millis)
    holdsTheRealChainTo(rig, 64)
    testKit.stop(rig.downloader)
  }

  // ── Seals computed ahead, on other threads (B-1246) ────────────────────────────────────────────────────────────────

  private val unreadable = ByteString(Array.fill(8)(0xff.toByte))

  /** Block import's header rules with the seals of [[EasySeal]], taken from an [[EthashSealPrewarm]] of its own as the
    * Ethash validator takes them from the process's, or computed where they are checked. [[unreadable]] is a nonce the
    * check throws for.
    */
  final private class PrewarmedSeals(executor: Executor, computing: () => Unit = () => ()):
    /** The blocks whose seal was computed, on any thread. */
    val computed = new ConcurrentLinkedQueue[BigInt]

    /** What was handed over, and what was let go: block numbers, a list for each run. */
    @volatile var begun: Vector[Seq[BigInt]] = Vector.empty
    @volatile var ended: Vector[Seq[BigInt]] = Vector.empty

    private def seal(header: BlockHeader, cache: EthashLightCache): Either[BlockHeaderError, BlockHeaderValid] =
      cache.epoch shouldBe 0L
      computed.add(header.number.value)
      computing()
      if header.nonce == unsealed then Left(BlockHeaderError.HeaderPoWError)
      else if header.nonce == unreadable then throw new IllegalStateException("no verdict on the seal")
      else Right(BlockHeaderValid)

    private val ecip1099 = mordorConfig.forkBlockNumbers.ecip1099BlockNumber.toLong
    private val caches = new EthashCacheProvider(build = (_, _) => Array(0))
    caches.forBlock(1L, ecip1099).epoch shouldBe 0L // held: seals of an epoch that is not are computed inline
    private val prewarm = new EthashSealPrewarm(caches, executor, check = seal(_, _))

    private object SealTaken extends BlockHeaderValidatorSkeleton:
      protected def validateEvenMore(
          header: BlockHeader
      )(implicit config: BlockchainConfig): Either[BlockHeaderError, BlockHeaderValid] =
        prewarm.take(header).getOrElse(seal(header, caches.forBlock(header.number.value.toLong, ecip1099)))

    private object Ahead extends SealsAhead:
      def begin(headers: Seq[BlockHeader]): Unit =
        begun :+= headers.map(_.number.value)
        val _ = prewarm.prewarm(headers)(using mordorConfig)
      def end(headers: Seq[BlockHeader]): Unit =
        ended :+= headers.map(_.number.value)
        prewarm.release(headers)(using mordorConfig)

    val check: HeaderChainCheck =
      new HeaderChainCheck.Validated(SealTaken, mordorConfig, 16, random = _ => 0, sealsAhead = Some(Ahead))

    /** The same rules, each seal computed where it is checked. */
    val plain: HeaderChainCheck = new HeaderChainCheck.Validated(SealTaken, mordorConfig, 16, random = _ => 0)

    def held: Int = prewarm.held

  /** Runs each task at once, on the thread that hands it over: every seal is computed before the first rule. */
  private val atOnce: Executor = (task: Runnable) => task.run()

  private def withWorkers[A](threads: Int)(f: Executor => A): A =
    val workers = Executors.newFixedThreadPool(threads)
    try f(workers)
    finally
      val _ = workers.shutdownNow()

  /** Blocks 1..64, `edits` made by block number, each header naming the (edited) one before it unless its edit says
    * otherwise: a header is bad for what its edit did to it, and for nothing else.
    */
  private def edited(edits: Map[Int, BlockHeader => BlockHeader]): IndexedSeq[BlockHeader] =
    real(1, 64)
      .scanLeft(genesis) { (prev, h) =>
        val linked = h.copy(parentHash = prev.hash)
        edits.get(h.number.value.toInt).fold(linked)(edit => edit(linked))
      }
      .tail

  /** What a node does with one response: what it stored, whom it blamed and for what, what it said, and the block it
    * asks for next.
    */
  final private case class Outcome(
      cursor: BigInt,
      tip: Option[ByteString],
      stored: Seq[Option[ByteString]],
      blamed: Vector[BlacklistReason],
      blamedInSync: Vector[BlacklistReason],
      said: List[String],
      next: BigInt
  )

  private def outcomeOf(check: HeaderChainCheck, response: IndexedSeq[BlockHeader]): Outcome =
    val rig = new Rig(check, target = BigInt(256), perRequest = 64, deferred = true, _ => ())
    val request = rig.nextRequest()
    val (next, events) =
      LogCapture.captureFrom(LogCapture.callingThreadOr(system.name), classOf[ChainDownloader].getName) {
        request.answer(response)
        rig.nextRequest().from
      }
    testKit.stop(rig.downloader)
    Outcome(
      cursor = rig.cursor,
      tip = rig.appState.getBackfillBestHeaderHash(),
      stored = (1 to 64).map(n => rig.storage.blockchainReader.getBlockHeaderByNumber(n).map(_.hash.value)),
      blamed = rig.blacklist.added.map(_._2),
      blamedInSync = rig.shared.added.map(_._2),
      said = events
        .map(_.getFormattedMessage)
        .filter(_.contains(HeaderChainCheck.LogTag))
        .map(_.replace(request.peerId.value, "the peer")),
      next = next
    )

  private val badSeal: BlockHeader => BlockHeader = _.copy(nonce = unsealed)
  private val throwingSeal: BlockHeader => BlockHeader = _.copy(nonce = unreadable)
  private val brokenLink: BlockHeader => BlockHeader = _.copy(parentHash = fromGenesis(10).hash)
  private val badDifficulty: BlockHeader => BlockHeader = _.copy(difficulty = Difficulty(BigInt(1)))

  // The seals checked in blocks 1..64: the first of each 16, and the last of the response.
  private val sampledBlocks: Seq[BigInt] = Seq(1, 17, 33, 49, 64).map(BigInt(_))

  "ChainDownloader with the seals computed ahead" should "store a valid run as it does without, each sampled seal computed once" taggedAs (
    UnitTest,
    ConsensusTest
  ) in withWorkers(3) { workers =>
    val inTurn = new PrewarmedSeals(atOnce)
    val expected = outcomeOf(inTurn.plain, edited(Map.empty))
    expected.cursor shouldBe BigInt(64)
    expected.next shouldBe BigInt(65)
    expected.blamed shouldBe empty
    inTurn.computed.asScala.toSeq shouldBe sampledBlocks
    inTurn.begun shouldBe empty

    Seq(atOnce, workers).foreach { executor =>
      val ahead = new PrewarmedSeals(executor)
      outcomeOf(ahead.check, edited(Map.empty)) shouldBe expected
      ahead.computed.asScala.toSeq.sorted shouldBe sampledBlocks // no fewer, no more, none twice
      ahead.begun shouldBe Vector(sampledBlocks)
      ahead.ended shouldBe ahead.begun
      ahead.held shouldBe 0
    }
  }

  // What is wrong with the response, by block number; the block that is refused, and for what. A seal is sampled at
  // blocks 1, 17, 33, 49 and 64.
  private val refusals: Seq[(String, Map[Int, BlockHeader => BlockHeader], Int, String)] = Seq(
    ("a bad seal at the first header", Map(1 -> badSeal), 1, "HeaderPoWError"),
    ("a bad seal in the middle", Map(33 -> badSeal), 33, "HeaderPoWError"),
    ("a bad seal at the last header", Map(64 -> badSeal), 64, "HeaderPoWError"),
    ("two bad seals", Map(17 -> badSeal, 49 -> badSeal), 17, "HeaderPoWError"),
    ("a bad seal after a broken parent link", Map(20 -> brokenLink, 33 -> badSeal), 20, "as its parent"),
    ("a bad seal before a broken parent link", Map(33 -> badSeal, 40 -> brokenLink), 33, "HeaderPoWError"),
    ("a bad seal on the header whose link is broken", Map(33 -> badSeal.andThen(brokenLink)), 33, "as its parent"),
    ("a bad seal after another rule's failure", Map(20 -> badDifficulty, 33 -> badSeal), 20, "HeaderDifficultyError"),
    ("a bad seal and a bad difficulty", Map(33 -> badSeal.andThen(badDifficulty)), 33, "HeaderDifficultyError"),
    ("a seal check that throws", Map(33 -> throwingSeal), 33, "no verdict on the seal"),
    ("a bad seal before one that throws", Map(17 -> badSeal, 33 -> throwingSeal), 17, "HeaderPoWError"),
    ("a seal that throws before a bad one", Map(17 -> throwingSeal, 33 -> badSeal), 17, "no verdict on the seal")
  )

  refusals.foreach { case (what, edits, refused, why) =>
    it should s"refuse a response with $what as it does without: the same header, for the same reason" taggedAs (
      UnitTest,
      ConsensusTest
    ) in withWorkers(3) { workers =>
      val response = edited(edits)
      val expected = outcomeOf(new PrewarmedSeals(atOnce).plain, response)
      expected.cursor shouldBe BigInt(0)
      expected.stored.flatten shouldBe empty
      expected.next shouldBe BigInt(1)
      expected.blamed.size shouldBe 1
      expected.said.size shouldBe 1
      expected.said.head should include(s"header $refused ")
      expected.said.head should include(why)
      val linkedTo = response.zip(genesis +: response).takeWhile((h, parent) => h.parentHash == parent.hash).size

      Seq(atOnce, workers).foreach { executor =>
        val ahead = new PrewarmedSeals(executor)
        outcomeOf(ahead.check, response) shouldBe expected
        ahead.begun shouldBe Vector(sampledBlocks.filter(_ <= linkedTo)) // none after a broken link
        ahead.ended shouldBe ahead.begun
        ahead.held shouldBe 0
      }
    }
  }

  it should "compute the seals of a run on several threads at once" taggedAs (
    UnitTest,
    ConsensusTest
  ) in withWorkers(2) { workers =>
    // Each seal check waits until two have begun: one thread alone would wait out the limit.
    val twoBegun = new CountDownLatch(2)
    val alone = new AtomicInteger(0)
    val seals = new PrewarmedSeals(
      workers,
      () =>
        twoBegun.countDown()
        if !twoBegun.await(30, TimeUnit.SECONDS) then
          val _ = alone.incrementAndGet()
    )
    val run = real(1, 64)
    val positions = seals.check.sealPositions(run, BigInt(256))
    val results = seals.check.withSealsAhead(genesis, run, positions, atMost = 64) {
      run.indices.map(i => seals.check.check(run(i), fromGenesis(i), positions(i)))
    }
    results.filter(_.isLeft) shouldBe empty
    alone.get shouldBe 0
    seals.computed.asScala.toSeq.sorted shouldBe sampledBlocks
  }

  it should "let go of the seals a run did not come to, though the check throws" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val waiting = mutable.Queue.empty[Runnable]
    val seals = new PrewarmedSeals((task: Runnable) => waiting.enqueue(task): Unit)
    val run = real(1, 64)
    val positions = seals.check.sealPositions(run, BigInt(256))
    an[IllegalStateException] should be thrownBy seals.check
      .withSealsAhead[Unit](genesis, run, positions, atMost = 64) {
        seals.held shouldBe sampledBlocks.size
        throw new IllegalStateException("the check ended early")
      }
    seals.ended shouldBe Vector(sampledBlocks)
    seals.held shouldBe 0
    waiting.size shouldBe sampledBlocks.size
    waiting.foreach(_.run())
    seals.computed.asScala shouldBe empty // a worker that comes to them now computes nothing
  }

  it should "tell the check the block of the last header it stored, and nothing of a refused response" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val told = new ConcurrentLinkedQueue[(BigInt, BigInt)]
    val check = new HeaderChainCheck.Validated(
      EasySeal,
      mordorConfig,
      16,
      random = _ => 0,
      onStored = (cursor, target) =>
        val _ = told.add((cursor, target))
    )
    val rig = new Rig(check, target = BigInt(100), perRequest = 64, deferred = true, _ => ())
    rig.nextRequest().answer(edited(Map(33 -> badSeal)))
    val again = rig.nextRequest()
    told.asScala shouldBe empty
    again.answer(real(1, 64))
    val rest = rig.nextRequest()
    rest.from shouldBe BigInt(65)
    told.asScala.toSeq shouldBe Seq((BigInt(64), BigInt(100)))
    rest.answer(real(65, 100))
    eventually(told.asScala.toSeq shouldBe Seq((BigInt(64), BigInt(100)), (BigInt(100), BigInt(100))))
    testKit.stop(rig.downloader)
  }

  it should "compute no seal of a response past where its headers stop following each other" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // Every header after the first claims a block next to the target, where every seal is checked.
    val nearTheTarget = (h: BlockHeader) => h.copy(number = BlockNumber(BigInt(250)))
    val unlinked = real(1, 1) ++ real(2, 64).map(nearTheTarget)
    // As above, each naming the one before it as its parent: only the numbers do not follow.
    val misnumbered = edited((2 to 64).map(_ -> nearTheTarget).toMap)
    Seq(unlinked, misnumbered).foreach { response =>
      new PrewarmedSeals(atOnce).check.sealPositions(response, BigInt(256)).count(identity) shouldBe 64
      val ahead = new PrewarmedSeals(atOnce)
      outcomeOf(ahead.check, response) shouldBe outcomeOf(new PrewarmedSeals(atOnce).plain, response)
      ahead.begun shouldBe Vector(Seq(BigInt(1)))
      ahead.computed.asScala.toSeq shouldBe Seq(BigInt(1))
    }
  }

  it should "compute no seal ahead past the number of headers asked for" taggedAs (UnitTest, ConsensusTest) in {
    val seals = new PrewarmedSeals(atOnce)
    val run = real(1, 100)
    seals.check.withSealsAhead(genesis, run, seals.check.sealPositions(run, BigInt(256)), atMost = 40)(())
    seals.begun shouldBe Vector(Seq(1, 17, 33).map(BigInt(_)))
  }
