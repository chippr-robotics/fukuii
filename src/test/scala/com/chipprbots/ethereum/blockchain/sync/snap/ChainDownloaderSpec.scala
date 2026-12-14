package com.chipprbots.ethereum.blockchain.sync.snap

import java.net.InetSocketAddress

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.ActorRef as TypedActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import scala.compiletime.asMatchable
import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.blockchain.sync.Blacklist
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistId
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistReason
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistReason.InvalidBodies
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.consensus.validators.std.MptListValidator
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostShanghai
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.BloomFilter
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.FrameReceipt
import com.chipprbots.ethereum.domain.FrameTxReceipt
import com.chipprbots.ethereum.domain.LegacyReceipt
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.domain.SignedTransaction
import com.chipprbots.ethereum.domain.SuccessOutcome
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.domain.TxLogEntry
import com.chipprbots.ethereum.ledger
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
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
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.rlp.rawDecode
import com.chipprbots.ethereum.testing.Tags.*

/** Unit tests for the Pekko Typed `ChainDownloader` (Group S6 migration).
  *
  * The actor is a `Behavior[Any]`, so the previous white-box assertions via `TestActorRef#underlyingActor` are no
  * longer possible. Behaviour is exercised through the public protocol (`Start` / `UpdateTarget` / `YieldToRegularSync`
  * / `GetProgress`) and observable side effects on `AppStateStorage` (the persisted backfill target). `GetProgress` is
  * used as a synchronisation barrier and as a liveness probe: a reply proves the dispatch loop did not wedge.
  */
class ChainDownloaderSpec
    extends ScalaTestWithActorTestKit()
    with AnyFlatSpecLike
    with Matchers
    with Eventually
    with org.scalamock.scalatest.MockFactory
    with TestSyncConfig:

  implicit private val classicSystem: org.apache.pekko.actor.ActorSystem = system.classicSystem

  // Regression for #1162: chain backfill keeps running in the background after SNAPSyncController
  // emits SnapSyncFinalized, but at lower priority. ChainDownloader needs a `YieldToRegularSync(n)`
  // message that mirrors `BoostConcurrency(n)` but downward — the SNAP controller sends it in
  // finalizeSnapSync() so backfill yields peer slots to forward sync.
  "ChainDownloader.YieldToRegularSync" should "carry the new concurrency budget" taggedAs UnitTest in {
    ChainDownloader.YieldToRegularSync(7).maxConcurrent shouldBe 7
  }

  it should "be a distinct message type from BoostConcurrency" taggedAs UnitTest in {
    val yielded: Any = ChainDownloader.YieldToRegularSync(7)
    val boosted: Any = ChainDownloader.BoostConcurrency(7)
    (yielded should not).equal(boosted)
  }

  // Behavioural test: the downloader's dispatch loop wedges if `maxConcurrentRequests` ever drops to
  // zero (the slot check `inFlightCount >= maxConcurrentRequests` would be true forever), stranding
  // the parent `SNAPSyncController` waiting for `ChainDownloader.Done` indefinitely. The handler clamps
  // to >=1. With no internal-state accessor on a Typed behavior, we assert the contract the clamp
  // protects: after YieldToRegularSync(0) the actor stays live and still answers GetProgress.
  "ChainDownloader" should "stay responsive after YieldToRegularSync(0) (clamp prevents dispatch wedge)" taggedAs UnitTest in {
    val (downloader, _, _) = newDownloader()
    downloader ! ChainDownloader.Start(BigInt(19_250_000))

    downloader ! ChainDownloader.YieldToRegularSync(0)
    expectProgress(downloader)

    downloader ! ChainDownloader.YieldToRegularSync(5)
    expectProgress(downloader)

    testKit.stop(downloader)
  }

  it should "stay responsive after BoostConcurrency then a downward YieldToRegularSync" taggedAs UnitTest in {
    val (downloader, _, _) = newDownloader()
    downloader ! ChainDownloader.Start(BigInt(19_250_000))

    downloader ! ChainDownloader.BoostConcurrency(16)
    expectProgress(downloader)

    downloader ! ChainDownloader.YieldToRegularSync(2)
    expectProgress(downloader)

    testKit.stop(downloader)
  }

  // Issue #1169: persist a BackfillTarget at Start so that a node killed mid-backfill can
  // resume standalone after restart.
  it should "persist BackfillTarget on Start so a restart can resume backfill" taggedAs UnitTest in {
    val (downloader, appStateStorage, _) = newDownloader()

    appStateStorage.getBackfillTarget() shouldBe BigInt(0)

    val target = BigInt(19_250_000)
    downloader ! ChainDownloader.Start(target)
    expectProgress(downloader) // barrier: Start has been processed

    appStateStorage.getBackfillTarget() shouldBe target

    testKit.stop(downloader)
  }

  // Issue #1169: an UpdateTarget message during the downloading phase persists the bumped
  // target so a restart resumes against the latest target rather than a stale one.
  it should "persist a bumped BackfillTarget on UpdateTarget" taggedAs UnitTest in {
    val (downloader, appStateStorage, _) = newDownloader()

    downloader ! ChainDownloader.Start(BigInt(1000))
    expectProgress(downloader)
    appStateStorage.getBackfillTarget() shouldBe BigInt(1000)

    downloader ! ChainDownloader.UpdateTarget(BigInt(1500))
    expectProgress(downloader)
    appStateStorage.getBackfillTarget() shouldBe BigInt(1500)

    // A target lower than the current one is ignored.
    downloader ! ChainDownloader.UpdateTarget(BigInt(1200))
    expectProgress(downloader)
    appStateStorage.getBackfillTarget() shouldBe BigInt(1500)

    testKit.stop(downloader)
  }

  // ── Defect 1: eth/69 receipt requests never completed ──────────────────────────────────────────────
  //
  // requestReceipts asked PeerRequestHandler for a Receipts68 response even when the peer negotiated ETH69, whose
  // MessageDecoder decodes the reply as Receipts69 (see ETH69MessageDecoder, network/p2p/MessageDecoders.scala).
  // PeerRequestHandler only forwards a reply matching its caller-supplied ResponseMsg type
  // (`case responseMsg: ResponseMsg` / `case _ => Behaviors.same` — PeerRequestHandler.scala); a Receipts69 never
  // matches Receipts68, so it was silently dropped and every eth/69 receipt request timed out. This drives the real
  // protocol end to end with real EphemDataSource-backed storage (EphemBlockchainTestSetup) rather than mocking
  // ChainDownloader's internals: real GetHandshakedPeers poll, real PeerRequestHandler spawn + PeerEventBus
  // subscriptions, a hand-built (but wire-accurate, via ETHPackets.ReceiptBloomFreeEnc) Receipts69 delivered through
  // the captured subscriber adapter, same as a real PeerEventBusActor would deliver it.
  it should "store receipts served by an eth/69 peer (Receipts69), not just eth/68's Receipts68" taggedAs UnitTest in {
    val req = receiptRequest(Capability.ETH69, receiptsRootOf(Seq(fixtureReceipt)), blacklistDuration = 5.seconds)

    // Deliver as the real PeerEventBusActor would: publish MessageFromPeer to the subscriber it captured.
    req.prhAdapter ! PeerEvent.MessageFromPeer(receipts69(req.requestId, fixtureReceipt), req.peerId)

    // The response travels test-thread -> PeerRequestHandler (child actor) -> downloader's prhResultAdapter
    // before handleReceipts69's store+commit runs — a GetProgress sent right after, straight to `downloader`
    // with no intermediate hop, could outrace it. Poll the observable storage effect instead of relying on a
    // single round-trip to win that race.
    eventually {
      req.storage.blockchainReader.getReceiptsByHash(req.header.hash) shouldBe Some(Seq(fixtureReceipt))
    }

    // Once the store is observed, a fresh GetProgress is guaranteed to be processed after it (same target actor,
    // sent from this point on) — confirms the stats counter moved too, not just the storage side effect.
    val progress = expectProgress(req.downloader)
    progress.receiptsDownloaded shouldBe BigInt(1)

    testKit.stop(req.downloader)
  }

  // A reply is matched to the request by position, and a fukuii server used to skip blocks it lacked, so a shifted
  // reply put later blocks' receipts under earlier hashes. Receipts must hash to their header's receiptsRoot before
  // they are stored; a reply that does not is dropped, the block re-queued, and the peer blacklisted.
  it should "not store receipts that do not hash to the header's receiptsRoot, and request them again" taggedAs UnitTest in {
    val req = receiptRequest(Capability.ETH69, receiptsRootOf(Seq(fixtureReceipt)), blacklistDuration = 50.millis)
    val wrongReceipt: Receipt =
      LegacyReceipt(SuccessOutcome, BigInt(42000), BloomFilter(ledger.BloomFilter.create(Nil)), Nil)

    req.prhAdapter ! PeerEvent.MessageFromPeer(receipts69(req.requestId, wrongReceipt), req.peerId)

    // Once the peer's blacklist lapses, the block is requested again rather than marked done.
    val again = req.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    again.message.underlyingMsg match
      case ETHPackets.GetReceipts(_, hashes) => hashes shouldBe Seq(req.header.hash.value)
      case other                             => fail(s"expected the block's receipts to be requested again, got $other")
    req.storage.blockchainReader.getReceiptsByHash(req.header.hash) shouldBe None
    expectProgress(req.downloader).receiptsDownloaded shouldBe BigInt(0)

    testKit.stop(req.downloader)
  }

  // EIP-8141 frame transaction receipts (B-906): a frame receipt is [6, gasUsed, payer, frames] on the eth/69 wire,
  // go-ethereum's shape, and the list must hash to the header's receiptsRoot with the consensus form of that receipt.
  private val fixtureFrameReceipt: Receipt =
    FrameTxReceipt(
      BigInt(30000),
      Address(ByteString(Array.fill[Byte](20)(0xaa.toByte))),
      Vector(
        FrameReceipt(
          FrameReceipt.Success,
          BigInt(21000),
          BigInt(5),
          Seq(TxLogEntry(Address(0xbb), Seq(ByteString(Array.fill[Byte](32)(0xcc.toByte))), ByteString(Array[Byte](1))))
        ),
        FrameReceipt(FrameReceipt.Skipped, BigInt(0), BigInt(0), Nil)
      )
    )

  it should "store a frame transaction's receipt served by an eth/69 peer, after the receiptsRoot check" taggedAs UnitTest in {
    val block = Seq[Receipt](fixtureReceipt, fixtureFrameReceipt)
    val req = receiptRequest(Capability.ETH69, receiptsRootOf(block), blacklistDuration = 5.seconds)

    req.prhAdapter ! PeerEvent.MessageFromPeer(
      ETHPackets.Receipts69(
        req.requestId,
        RLPList(RLPList(block.map(r => ETHPackets.ReceiptBloomFreeEnc(r).toRLPEncodable)*))
      ),
      req.peerId
    )

    eventually {
      req.storage.blockchainReader.getReceiptsByHash(req.header.hash) shouldBe Some(block)
    }
    testKit.stop(req.downloader)
  }

  it should "blacklist a peer whose frame receipt is malformed, store nothing and request the block again" taggedAs UnitTest in {
    val req = receiptRequest(
      Capability.ETH69,
      receiptsRootOf(Seq(fixtureFrameReceipt)),
      blacklistDuration = 50.millis
    )
    // the right receipt, but with a 19-byte payer (go-ethereum: "invalid payer length")
    val shortPayer = RLPList(
      RLPValue(Array[Byte](6)),
      RLPValue(Array[Byte](0x75, 0x30)),
      RLPValue(Array.fill[Byte](19)(0xaa.toByte)),
      RLPList()
    )

    req.prhAdapter ! PeerEvent.MessageFromPeer(
      ETHPackets.Receipts69(req.requestId, RLPList(RLPList(shortPayer))),
      req.peerId
    )

    val again = req.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    again.message.underlyingMsg match
      case ETHPackets.GetReceipts(_, hashes) => hashes shouldBe Seq(req.header.hash.value)
      case other                             => fail(s"expected the block's receipts to be requested again, got $other")
    req.storage.blockchainReader.getReceiptsByHash(req.header.hash) shouldBe None
    expectProgress(req.downloader).receiptsDownloaded shouldBe BigInt(0)
    testKit.stop(req.downloader)
  }

  // The ETC path: core-geth serves eth/68, decoded inline in handleReceipts. go-ethereum's own eth/68 encoding of six
  // receipts (legacy, a failed type-2 with a log, type-1, a pre-Byzantium state root, types 3 and 4) must pass the
  // receiptsRoot check against go-ethereum's root for them (ReceiptWireFormatSpec) and be stored.
  it should "store go-ethereum's eth/68 receipts when they hash to the header's receiptsRoot" taggedAs UnitTest in {
    val gethRoot =
      TrieRoot(ByteString(Hex.decode("41dece3b55a3dc635cae82a36884aa29aa401ced1423803347ea54b7a2700940")))
    val req = receiptRequest(Capability.ETH68, gethRoot, blacklistDuration = 5.seconds)
    val gethEth68BlockList: Array[Byte] =
      val is = getClass.getResourceAsStream("/eth68-receipt-list-go-ethereum.rlp")
      try is.readAllBytes()
      finally is.close()

    req.prhAdapter ! PeerEvent.MessageFromPeer(
      ETHPackets.Receipts68(req.requestId, RLPList(rawDecode(gethEth68BlockList))),
      req.peerId
    )

    eventually {
      req.storage.blockchainReader.getReceiptsByHash(req.header.hash).map(_.size) shouldBe Some(6)
    }
    testKit.stop(req.downloader)
  }

  // ── Deferred backfill (SNAP IO-contention fix) ──────────────────────────────────────────────────────

  final private case class PeerSetup(
      storage: EphemBlockchainTestSetup,
      downloader: TypedActorRef[ChainDownloader.Command],
      networkPeerManager: TestProbe,
      peerEventBus: TestProbe,
      peerId: PeerId
  )

  /** A downloader with one registered ETH68 peer over real storage; the peer-list poll is answered and the registration
    * barrier observed, so a dispatch after this call can see the peer.
    */
  private def peerSetup(
      deferBodiesAndReceipts: Boolean,
      configure: EphemBlockchainTestSetup => Unit,
      emptyHeaderBackoff: Option[FiniteDuration] = None,
      nowMs: () => Long = () => System.currentTimeMillis()
  ): PeerSetup =
    val storage = new EphemBlockchainTestSetup {}
    configure(storage)
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()
    val peerId = PeerId("defer-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val status = RemoteStatus(
      Capability.ETH68,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    val info = PeerInfo(status, status.chainWeight, forkAccepted = true, BigInt(1000), status.bestHash)
    val downloader = testKit.spawn(
      ChainDownloader(
        headerChainCheck = HeaderChainCheck.LinkOnly,
        blockchainReader = storage.blockchainReader,
        blockchainWriter = storage.blockchainWriter,
        appStateStorage = storage.storagesInstance.storages.appStateStorage,
        networkPeerManager = networkPeerManager.ref,
        peerEventBus = peerEventBus.ref,
        syncConfig = defaultSyncConfig.copy(blockHeadersPerRequest = 1000),
        replyTo = replyToProbe.ref,
        maxConcurrentRequests = 4,
        deferBodiesAndReceipts = deferBodiesAndReceipts,
        emptyHeaderBackoff = emptyHeaderBackoff,
        nowMs = nowMs
      ),
      s"chain-downloader-defer-${System.nanoTime()}"
    )
    networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds).replyTo !
      NetworkPeerManagerActor.HandshakedPeers(Map(peer -> info))
    peerEventBus.expectMsgType[SubscribeCmd](5.seconds).to shouldBe PeerDisconnectedClassifier(
      PeerSelector.WithId(peerId)
    )
    // Later peer-list polls are noise for what the tests below assert.
    networkPeerManager.ignoreMsg { case _: NetworkPeerManagerActor.GetHandshakedPeersCmd => true }
    PeerSetup(storage, downloader, networkPeerManager, peerEventBus, peerId)

  it should "fetch no body or receipt while deferred, and fetch them once released" taggedAs UnitTest in {
    val header = BlockHelpers.generateBlock(BlockHelpers.genesis).header
    val ps = peerSetup(
      deferBodiesAndReceipts = true,
      st =>
        st.blockchainWriter.storeBlockHeader(header).commit()
        st.storagesInstance.storages.appStateStorage.putBackfillBestHeader(BigInt(1)).commit()
    )

    ps.downloader ! ChainDownloader.Start(BigInt(1))
    ps.downloader ! ChainDownloader.BoostConcurrency(4) // forces a synchronous dispatch
    ps.downloader ! ChainDownloader.UpdateTarget(BigInt(1)) // pivot refresh while deferred: still nothing queued
    expectProgress(ps.downloader) // barrier: everything above has been processed
    ps.networkPeerManager.msgAvailable shouldBe false // no GetBlockBodies / GetReceipts / GetBlockHeaders sent

    ps.downloader ! ChainDownloader.ReleaseBodiesAndReceipts
    val sent = ps.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    sent.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) => hashes shouldBe Seq(header.hash.value)
      case other => fail(s"expected the deferred body to be requested on release, got $other")

    testKit.stop(ps.downloader)
  }

  // spec 018 C5a (B-301): the window below a pivot. A sync that hands off on the unified state layout holds until the
  // bodies of the pivot and the five below it are stored; nothing else fetches them while bodies are deferred.
  it should "fetch the bodies it is asked for while bodies are deferred, and no other" taggedAs UnitTest in {
    val first = BlockHelpers.generateBlock(BlockHelpers.genesis)
    val second = BlockHelpers.generateBlock(first).header
    val ps = peerSetup(
      deferBodiesAndReceipts = true,
      st =>
        st.blockchainWriter.storeBlockHeader(first.header).and(st.blockchainWriter.storeBlockHeader(second)).commit()
        st.storagesInstance.storages.appStateStorage.putBackfillBestHeader(BigInt(2)).commit()
    )

    ps.downloader ! ChainDownloader.Start(BigInt(2))
    ps.downloader ! ChainDownloader.BoostConcurrency(4) // forces a synchronous dispatch
    expectProgress(ps.downloader)
    ps.networkPeerManager.msgAvailable shouldBe false

    ps.downloader ! ChainDownloader.FetchBodies(Seq(second.hash.value))

    val sent = ps.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    sent.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) => hashes shouldBe Seq(second.hash.value)
      case other                                => fail(s"expected the body asked for to be requested, got $other")
    withClue("the body of the block below it stays deferred: ") {
      expectProgress(ps.downloader)
      ps.networkPeerManager.msgAvailable shouldBe false
    }

    testKit.stop(ps.downloader)
  }

  it should "not ask again for a body that is on its way, that is stored, or whose header it does not hold" taggedAs UnitTest in {
    val first = BlockHelpers.generateBlock(BlockHelpers.genesis)
    val second = BlockHelpers.generateBlock(first).header
    val unknown = ByteString(Array.fill[Byte](32)(9))
    val ps = peerSetup(
      deferBodiesAndReceipts = true,
      st =>
        // the first block whole, the second's header alone
        st.blockchainWriter.storeBlock(first).and(st.blockchainWriter.storeBlockHeader(second)).commit()
        st.storagesInstance.storages.appStateStorage.putBackfillBestHeader(BigInt(2)).commit()
    )

    ps.downloader ! ChainDownloader.Start(BigInt(2))
    ps.downloader ! ChainDownloader.FetchBodies(Seq(second.hash.value, first.header.hash.value, unknown))
    val sent = ps.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    sent.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) => hashes shouldBe Seq(second.hash.value)
      case other                                => fail(s"expected one body to be requested, got $other")

    // asked again while the request is in flight, as a hold's tick does
    ps.downloader ! ChainDownloader.FetchBodies(Seq(second.hash.value, first.header.hash.value, unknown))
    ps.downloader ! ChainDownloader.BoostConcurrency(4) // a dispatch: nothing is queued for it
    withClue("the body on its way is not queued a second time: ")(expectProgress(ps.downloader).bodiesQueued shouldBe 0)
    ps.networkPeerManager.msgAvailable shouldBe false

    testKit.stop(ps.downloader)
  }

  it should "fetch the bodies of the target and the five below it first when bodies are released" taggedAs UnitTest in {
    val chain =
      Iterator.iterate(BlockHelpers.generateBlock(BlockHelpers.genesis))(BlockHelpers.generateBlock).take(9).toVector
    chain.last.header.difficulty.value should be > BigInt(0)
    val ps = peerSetup(
      deferBodiesAndReceipts = true,
      st =>
        chain.foreach(block => st.blockchainWriter.storeBlockHeader(block.header).commit())
        st.storagesInstance.storages.appStateStorage.putBackfillBestHeader(BigInt(9)).commit()
    )

    ps.downloader ! ChainDownloader.Start(BigInt(9))
    ps.downloader ! ChainDownloader.ReleaseBodiesAndReceipts

    val sent = ps.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    sent.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) =>
        // a request takes five bodies (the test's batch): the window from the top, before any block from the bottom
        hashes shouldBe chain.takeRight(5).reverse.map(_.header.hash.value)
      case other => fail(s"expected bodies to be requested on release, got $other")

    testKit.stop(ps.downloader)
  }

  it should "count the target and five below it as the window: the sixth is fetched before the lowest block" taggedAs UnitTest in {
    val chain =
      Iterator.iterate(BlockHelpers.generateBlock(BlockHelpers.genesis))(BlockHelpers.generateBlock).take(9).toVector
    val ps = peerSetup(
      deferBodiesAndReceipts = true,
      st =>
        // blocks 5 to 9 whole; of blocks 1 to 4 the headers alone. The window below 9 reaches down to 4.
        chain.take(4).foreach(block => st.blockchainWriter.storeBlockHeader(block.header).commit())
        chain.drop(4).foreach(block => st.blockchainWriter.storeBlock(block).commit())
        st.storagesInstance.storages.appStateStorage.putBackfillBestHeader(BigInt(9)).commit()
    )

    ps.downloader ! ChainDownloader.Start(BigInt(9))
    ps.downloader ! ChainDownloader.ReleaseBodiesAndReceipts

    val sent = ps.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    sent.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) =>
        hashes shouldBe (chain(3) +: chain.take(3)).map(_.header.hash.value)
      case other => fail(s"expected bodies to be requested on release, got $other")

    testKit.stop(ps.downloader)
  }

  it should "fetch from the lowest block at a release where the target has no difficulty: no ommers are checked above it" taggedAs UnitTest in {
    val chain = BlockHelpers
      .generateChain(
        9,
        BlockHelpers.genesis,
        block => block.copy(header = block.header.copy(difficulty = com.chipprbots.ethereum.domain.Difficulty.Zero))
      )
      .toVector
    val ps = peerSetup(
      deferBodiesAndReceipts = true,
      st =>
        chain.foreach(block => st.blockchainWriter.storeBlockHeader(block.header).commit())
        st.storagesInstance.storages.appStateStorage.putBackfillBestHeader(BigInt(9)).commit()
    )

    ps.downloader ! ChainDownloader.Start(BigInt(9))
    ps.downloader ! ChainDownloader.ReleaseBodiesAndReceipts

    val sent = ps.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    sent.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) => hashes shouldBe chain.take(5).map(_.header.hash.value)
      case other                                => fail(s"expected bodies to be requested on release, got $other")

    testKit.stop(ps.downloader)
  }

  // CQ-020-07: SNAP finalization wrote `BlockBody.empty` under the pivot, and a presence-only check never replaced it.
  it should "fetch again a stored body whose shape contradicts its header (the placeholder pivot body)" taggedAs UnitTest in {
    val header = BlockHelpers.generateBlock(BlockHelpers.genesis).header // non-empty transactionsRoot / ommersHash
    val ps = peerSetup(
      deferBodiesAndReceipts = false,
      st =>
        st.blockchainWriter.storeBlock(Block(header, BlockBody.empty)).commit()
        st.storagesInstance.storages.appStateStorage.putBackfillBestHeader(BigInt(1)).commit()
    )

    ps.downloader ! ChainDownloader.Start(BigInt(1))
    ps.downloader ! ChainDownloader.BoostConcurrency(4) // forces a synchronous dispatch
    val sent = ps.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    sent.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) => hashes shouldBe Seq(header.hash.value)
      case other => fail(s"expected the placeholder body to be requested again, got $other")

    testKit.stop(ps.downloader)
  }

  // An excluded peer is never asked again, so nothing but the clock can end its exclusion. With a backoff set, one
  // transient empty reply must not exclude the peer for good (it would stall the header download on a small peer set).
  it should "ask a peer for headers again once its empty-reply exclusion has lapsed (and not before)" taggedAs UnitTest in {
    val clock = new java.util.concurrent.atomic.AtomicLong(1_000_000L)
    val ps = peerSetup(
      deferBodiesAndReceipts = true,
      _ => (),
      emptyHeaderBackoff = Some(700.millis),
      nowMs = () => clock.get()
    )
    ps.downloader ! ChainDownloader.Start(BigInt(10))
    ps.downloader ! ChainDownloader.BoostConcurrency(4)
    val sub = (1 to 2).map(_ => ps.peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    val adapter = sub
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(_)), ref)
            if codes.contains(Codes.BlockHeadersCode) =>
          ref
      }
      .getOrElse(fail("no header subscription"))
    val first = ps.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val requestId = first.message.underlyingMsg match
      case ETHPackets.GetBlockHeaders(id, _, _, _, _) => id
      case other                                      => fail(s"unexpected $other")

    adapter ! PeerEvent.MessageFromPeer(ETHPackets.BlockHeaders(requestId, Nil), ps.peerId)
    expectProgress(ps.downloader) // the empty reply has been processed: the peer is now excluded
    ps.downloader ! ChainDownloader.BoostConcurrency(4)
    expectProgress(ps.downloader)
    ps.networkPeerManager.msgAvailable shouldBe false // excluded: nothing sent

    clock.addAndGet(701) // the exclusion lapses (700 ms) on the injected clock; no real waiting
    ps.downloader ! ChainDownloader.BoostConcurrency(4)
    ps.networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)

    testKit.stop(ps.downloader)
  }

  it should "not refill the queues while either one is still above the low-water mark" taggedAs UnitTest in {
    val total = 5000
    val genesisHeader = BlockHelpers.genesis.header
    val ps = peerSetup(
      deferBodiesAndReceipts = true,
      st =>
        (1 to total).foreach { n =>
          st.blockchainWriter
            .storeBlockHeader(genesisHeader.copy(number = com.chipprbots.ethereum.domain.BlockNumber(n)))
            .commit()
        }
        st.storagesInstance.storages.appStateStorage.putBackfillBestHeader(BigInt(total)).commit()
    )
    ps.downloader ! ChainDownloader.Start(BigInt(total))
    ps.downloader ! ChainDownloader.ReleaseBodiesAndReceipts
    ps.downloader ! ChainDownloader.BoostConcurrency(1)
    val first = expectProgress(ps.downloader)
    // Several dispatches while both queues hold ~2000 (> low water 1000): no further window is scanned.
    (1 to 3).foreach(_ => ps.downloader ! ChainDownloader.BoostConcurrency(1))
    val later = expectProgress(ps.downloader)
    later.bodiesQueued should be <= first.bodiesQueued
    later.receiptsQueued should be <= first.receiptsQueued
    testKit.stop(ps.downloader)
  }

  // Release must not walk the chain: 24M RocksDB reads and millions of hashes in heap on mainnet. The queues are fed
  // lazily, a bounded window of headers at a time.
  it should "release a deferred backfill cheaply: bodies/receipts are queued in bounded windows, not over the whole chain" taggedAs UnitTest in {
    val total = 20000
    val genesisHeader = BlockHelpers.genesis.header
    val ps = peerSetup(
      deferBodiesAndReceipts = true,
      st =>
        (1 to total).foreach { n =>
          st.blockchainWriter
            .storeBlockHeader(genesisHeader.copy(number = com.chipprbots.ethereum.domain.BlockNumber(n)))
            .commit()
        }
        st.storagesInstance.storages.appStateStorage.putBackfillBestHeader(BigInt(total)).commit()
    )
    ps.downloader ! ChainDownloader.Start(BigInt(total))
    val beforeRelease = expectProgress(ps.downloader)
    beforeRelease.bodiesQueued shouldBe 0 // deferred: nothing queued even with 20k headers stored
    beforeRelease.receiptsQueued shouldBe 0

    ps.downloader ! ChainDownloader.ReleaseBodiesAndReceipts
    ps.downloader ! ChainDownloader.BoostConcurrency(1) // one dispatch -> one bounded refill
    val afterRelease = expectProgress(ps.downloader)
    afterRelease.bodiesQueued should be > 0
    afterRelease.bodiesQueued should be <= 2000 + 50 // one window (minus the few requested), not 20000
    afterRelease.receiptsQueued should be <= 2000 + 50

    testKit.stop(ps.downloader)
  }

  private val fixtureReceipt: Receipt =
    LegacyReceipt(SuccessOutcome, BigInt(21000), BloomFilter(ledger.BloomFilter.create(Nil)), Nil)

  private def receipts69(requestId: BigInt, receipt: Receipt): ETHPackets.Receipts69 =
    ETHPackets.Receipts69(requestId, RLPList(RLPList(ETHPackets.ReceiptBloomFreeEnc(receipt).toRLPEncodable)))

  private def receipts70(
      requestId: BigInt,
      lastBlockIncomplete: Boolean,
      blocks: Seq[Seq[Receipt]]
  ): ETHPackets.Receipts70 =
    ETHPackets.Receipts70(
      requestId,
      lastBlockIncomplete,
      RLPList(blocks.map(receipts => RLPList(receipts.map(r => ETHPackets.ReceiptBloomFreeEnc(r).toRLPEncodable)*))*)
    )

  /** The receipts-trie root block validation checks (MptListValidator). */
  private def receiptsRootOf(receipts: Seq[Receipt]): TrieRoot =
    val trie = MerklePatriciaTrie[Int, Receipt](StateStorage.getReadOnlyStorage(EphemDataSource()))(using
      MptListValidator.intByteArraySerializable,
      Receipt.byteArraySerializable
    )
    TrieRoot(ByteString(receipts.zipWithIndex.foldLeft(trie)((t, r) => t.put(r._2, r._1)).getRootHash))

  /** The transactions-trie root StdBlockValidator.validateTransactionRoot checks. */
  private def transactionsRootOf(transactions: Seq[SignedTransaction]): TrieRoot =
    val trie = MerklePatriciaTrie[Int, SignedTransaction](StateStorage.getReadOnlyStorage(EphemDataSource()))(using
      MptListValidator.intByteArraySerializable,
      SignedTransaction.byteArraySerializable
    )
    TrieRoot(ByteString(transactions.zipWithIndex.foldLeft(trie)((t, r) => t.put(r._2, r._1)).getRootHash))

  // kec256(rlp([])) — the universal "empty list" hash. Every body used below has an empty ommers list, so this is
  // the ommersHash StdBlockValidator.validateOmmersHash always expects for them.
  private val EmptyOmmersHash: BlockHash =
    BlockHash(ByteString(Hex.decode("1dcc4de8dec75d7aab85b567b6ccd41ad312451b948a7413f0a142fd40d49347")))

  /** A header whose transactionsRoot/ommersHash genuinely match `body` (StdBlockValidator.validateHeaderAndBody, the
    * check handleBodies now makes — #18/#C). BlockHelpers.generateBlock/generateChain deliberately do not keep a
    * block's header and body cryptographically consistent (they inherit the parent's roots unchanged and are reused
    * across the suite for tests where that property doesn't matter), so any header used to carry a body through
    * handleBodies in this file needs its roots computed for real. Every body here has an empty ommers list.
    */
  private def headerMatching(template: BlockHeader, body: BlockBody): BlockHeader =
    template.copy(transactionsRoot = transactionsRootOf(body.transactionList), ommersHash = EmptyOmmersHash)

  private def signedTx(payloadSeed: ByteString): SignedTransaction =
    SignedTransaction.sign(BlockHelpers.defaultTx.copy(payload = payloadSeed), BlockHelpers.keyPair, None)

  /** A real CacheBasedBlacklist (so isBlacklisted still works) that also records every `add` call's reason, so a test
    * can assert not just "the peer ended up blacklisted" but which specific BlacklistReason was given — Forge's review
    * noted the existing reject test only ever inferred blacklisting indirectly (via a retry after a short
    * blacklistDuration lapses), never asserting isBlacklisted or the reason directly.
    */
  final private class RecordingBlacklist extends Blacklist:
    private val delegate = CacheBasedBlacklist.empty(1000)
    private var recorded: Vector[(BlacklistId, BlacklistReason)] = Vector.empty
    def addedReasons: Vector[(BlacklistId, BlacklistReason)] = recorded
    override def isBlacklisted(id: BlacklistId): Boolean = delegate.isBlacklisted(id)
    override def add(id: BlacklistId, duration: FiniteDuration, reason: BlacklistReason): Unit =
      recorded :+= (id -> reason)
      delegate.add(id, duration, reason)
    override def remove(id: BlacklistId): Unit = delegate.remove(id)
    override def keys: Set[BlacklistId] = delegate.keys

  final private case class ReceiptRequest(
      storage: EphemBlockchainTestSetup,
      downloader: TypedActorRef[ChainDownloader.Command],
      networkPeerManager: TestProbe,
      prhAdapter: TypedActorRef[PeerEvent],
      requestId: BigInt,
      header: BlockHeader,
      peerId: PeerId
  )

  /** Drives the real protocol end to end with real EphemDataSource-backed storage (EphemBlockchainTestSetup) rather
    * than mocking ChainDownloader's internals: real GetHandshakedPeers poll, real PeerRequestHandler spawn and
    * PeerEventBus subscriptions. Leaves the downloader having sent one peer, at `capability`, a GetReceipts for one
    * stored block whose header carries `receiptsRoot`.
    */
  private def receiptRequest(
      capability: Capability,
      receiptsRoot: TrieRoot,
      blacklistDuration: FiniteDuration
  ): ReceiptRequest =
    val storage = new EphemBlockchainTestSetup {}
    // Same data source as the block store: a receipt write and its cursor commit as one batch.
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    // One header stored beyond genesis with its body already present but no receipts. findBestStoredHeader's
    // queue-rebuild pass (triggered by Start) then seeds only receiptsQueue — with a single peer and bodies
    // taking dispatch priority over receipts, an empty bodiesQueue is what guarantees the one available
    // request slot goes to a receipts fetch instead.
    // The stored body has the generated block's shape (its lists are non-empty like its header's roots): a body that
    // contradicts its header's shape counts as missing and would be fetched again (CQ-020-07), taking the slot.
    val block = BlockHelpers.generateBlock(BlockHelpers.genesis)
    val header: BlockHeader = block.header.copy(receiptsRoot = receiptsRoot)
    storage.blockchainWriter
      .storeBlockHeader(header)
      .and(storage.blockchainWriter.storeBlockBody(header.hash, block.body))
      .commit()
    // Fast-skip cursor (#1169): tells findBestStoredHeader block 1 is our best header without needing genesis
    // itself in storage.
    appStateStorage.putBackfillBestHeader(BigInt(1)).commit()

    val peerId = PeerId(s"$capability-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus = RemoteStatus(
      capability,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(1),
      bestBlockHash = peerStatus.bestHash
    )

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = defaultSyncConfig.copy(blacklistDuration = blacklistDuration),
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4
        ),
        s"chain-downloader-eth69-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))

    // Barrier: PeerListHelper.updatePeers sends this subscribe as the last step of processing HandshakedPeersMsg,
    // and `peers = updated` (the mutation that makes the peer visible to dispatchRequests) executes earlier in that
    // same synchronous call — so observing this proves the peer is registered before Start/BoostConcurrency below
    // can race it.
    val peerAddSub = peerEventBus.expectMsgType[SubscribeCmd](5.seconds)
    peerAddSub.to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peerId))

    downloader ! ChainDownloader.Start(BigInt(1))
    // BoostConcurrency's handler calls dispatchRequests() synchronously — forces an immediate dispatch instead of
    // waiting on the real 2-second Dispatch timer.
    downloader ! ChainDownloader.BoostConcurrency(4)

    // The spawned PeerRequestHandler subscribes twice with the same adapter (disconnect classifier + message
    // classifier); only it ever subscribes with a MessageClassifier, so that uniquely identifies its adapter.
    val prhSubs = (1 to 2).map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    val prhAdapter: TypedActorRef[PeerEvent] = prhSubs
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
            if codes.contains(Codes.ReceiptsCode) && pid == peerId =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier(ReceiptsCode) SubscribeCmd among: $prhSubs"))

    val sendCmd = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    sendCmd.peerId shouldBe peerId
    val requestId = sendCmd.message.underlyingMsg match
      case ETHPackets.GetReceipts(reqId, hashes) =>
        hashes shouldBe Seq(header.hash.value)
        reqId
      case other => fail(s"expected a plain GetReceipts (same wire form as eth/68), got $other")

    ReceiptRequest(storage, downloader, networkPeerManager, prhAdapter, requestId, header, peerId)

  // ── Defect 2: a failed request lost its batch ───────────────────────────────────────────────────────
  //
  // `PeerResult(RequestFailed(...))` removed the failed peer from bodyRequestPeers/receiptRequestPeers without
  // re-queuing the hashes it had in flight. bodiesQueue/receiptsQueue then permanently lost those hashes;
  // checkCompletion saw every queue empty and declared the backfill COMPLETE (clearing its cursors) while the
  // bodies/receipts were never actually fetched.
  it should "re-queue a peer's in-flight body hashes on RequestFailed instead of losing them" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage =
      storage.storagesInstance.storages.appStateStorage // same data source: a receipt write and its cursor commit as one batch
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    // Header stored with receipts already marked done (storing an empty Seq answers findBestStoredHeader's
    // getReceiptsByHash(...).isEmpty check with `false`) but no body — isolates dispatch to a pure bodies fetch on
    // a single peer, so the request that fails and must be re-queued is unambiguous.
    val header1: BlockHeader = BlockHelpers.generateBlock(BlockHelpers.genesis).header
    storage.blockchainWriter
      .storeBlockHeader(header1)
      .and(storage.blockchainWriter.storeReceipts(header1.hash, Seq.empty))
      .commit()
    appStateStorage.putBackfillBestHeader(BigInt(1)).commit()

    val peerId = PeerId("failing-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus = RemoteStatus(
      Capability.ETH68,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("fail-best-hash"),
      ByteString("fail-genesis-hash")
    )
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(1),
      bestBlockHash = peerStatus.bestHash
    )

    // RequestFailed blacklists the peer (unchanged behaviour — "keep the blacklisting"), and with only one
    // handshaked peer the re-dispatch of the re-queued hash can only happen once that blacklist window expires.
    // Shrink it so the fixed-code path re-dispatches within a couple of Dispatch ticks instead of the real
    // 5-second default.
    val fastBlacklistSyncConfig = defaultSyncConfig.copy(blacklistDuration = 50.millis)

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = fastBlacklistSyncConfig,
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4
        ),
        s"chain-downloader-refail-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))

    val peerAddSub = peerEventBus.expectMsgType[SubscribeCmd](5.seconds)
    peerAddSub.to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peerId))

    downloader ! ChainDownloader.Start(BigInt(1))
    downloader ! ChainDownloader.BoostConcurrency(4)

    val prhSubs = (1 to 2).map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    val prhAdapter: TypedActorRef[PeerEvent] = prhSubs
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
            if codes.contains(Codes.BlockBodiesCode) && pid == peerId =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier(BlockBodiesCode) SubscribeCmd among: $prhSubs"))

    val firstSend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    firstSend.peerId shouldBe peerId
    firstSend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) => hashes shouldBe Seq(header1.hash.value)
      case other                                => fail(s"expected GetBlockBodies, got $other")

    // Simulate the connection closing before a reply arrives. PeerRequestHandler turns this into
    // RequestFailed(_, peer, "connection closed"), delivered to ChainDownloader as PeerResult(RequestFailed(...)).
    prhAdapter ! PeerEvent.PeerDisconnected(peerId)

    // Fixed code: dispatchRequests() re-dispatches the re-queued hash to the same peer (ChainDownloader's own
    // handshaked-peer list is untouched — we never fed a disconnect to ITS OWN peerDisconnectedAdapter, only to
    // the PeerRequestHandler's). Unfixed code: the hash is gone from every queue, so no second SendMessageCmd
    // arrives and this times out.
    val secondSend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    secondSend.peerId shouldBe peerId
    secondSend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) => hashes shouldBe Seq(header1.hash.value)
      case other                                => fail(s"expected a re-issued GetBlockBodies, got $other")

    // The backfill must not have declared itself complete off the back of the failed request.
    replyToProbe.expectNoMessage(300.millis)

    testKit.stop(downloader)
  }

  // ── Defect 3 (#32): eth/70 partial-receipt resume ordering ─────────────────────────────────────────
  //
  // requestReceipts only ever sends firstBlockResumeIdx for batch.head — GetReceipts70's wire format can only
  // resume ONE block per request (go-ethereum's serviceGetReceiptsQuery70 only reads index 0). handleReceipts70's
  // own re-queue used to push any hashes the peer never even attempted ("remaining") in FRONT of the hash it just
  // buffered a partial for, so the very next batch could have the buffered-partial hash anywhere but batch.head.
  // The peer then (correctly, per protocol) sends that block's receipts fresh from index 0, and the old code
  // merged them with the STALE buffered prefix — duplicating the first k receipts, failing the receiptsRoot
  // check, re-queuing the block a third time, and blacklisting the peer that answered honestly.
  it should "not duplicate a truncated eth/70 block's receipts when it is displaced from the next batch's head" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    // Ascending rescan order (#33 follow-up): header1 (the lower block number) is batch.head in round 1, so it
    // carries the 3-receipt set that gets truncated; header2 is the "remaining" (never-attempted) one with a
    // single receipt — the reverse pairing from before the rescan order flipped from descending to ascending.
    val r0 = LegacyReceipt(SuccessOutcome, BigInt(30000), BloomFilter(ledger.BloomFilter.create(Nil)), Nil)
    val r1 = LegacyReceipt(SuccessOutcome, BigInt(31000), BloomFilter(ledger.BloomFilter.create(Nil)), Nil)
    val r2 = LegacyReceipt(SuccessOutcome, BigInt(32000), BloomFilter(ledger.BloomFilter.create(Nil)), Nil)
    val header1Receipts: Seq[Receipt] = Seq(r0, r1, r2)
    val header2Receipts: Seq[Receipt] =
      Seq(LegacyReceipt(SuccessOutcome, BigInt(21000), BloomFilter(ledger.BloomFilter.create(Nil)), Nil))

    val chain = BlockHelpers.generateChain(2, BlockHelpers.genesis)
    val header1: BlockHeader = chain(0).header.copy(receiptsRoot = receiptsRootOf(header1Receipts))
    val header2: BlockHeader = chain(1).header.copy(receiptsRoot = receiptsRootOf(header2Receipts))

    storage.blockchainWriter
      .storeBlockHeader(header1)
      .and(storage.blockchainWriter.storeBlockBody(header1.hash, chain(0).body)) // shape matches: not re-fetched
      .and(storage.blockchainWriter.storeBlockHeader(header2))
      .and(storage.blockchainWriter.storeBlockBody(header2.hash, chain(1).body))
      .commit()
    appStateStorage.putBackfillBestHeader(BigInt(2)).commit()

    val peerId = PeerId("eth70-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus = RemoteStatus(
      Capability.ETH70,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(2),
      bestBlockHash = peerStatus.bestHash
    )

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = defaultSyncConfig.copy(blacklistDuration = 5.seconds),
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4
        ),
        s"chain-downloader-eth70-resume-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))
    val peerAddSub = peerEventBus.expectMsgType[SubscribeCmd](5.seconds)
    peerAddSub.to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peerId))

    downloader ! ChainDownloader.Start(BigInt(2))
    downloader ! ChainDownloader.BoostConcurrency(4)

    val prhSubs1 = (1 to 2).map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    val prhAdapter: TypedActorRef[PeerEvent] = prhSubs1
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
            if codes.contains(Codes.ReceiptsCode) && pid == peerId =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier(ReceiptsCode) SubscribeCmd among: $prhSubs1"))

    // Round 1: findBestStoredHeader's restart-rebuild scan now walks block numbers UP from the floor (#33
    // follow-up — ascending, so the lowest missing block is dispatched first), so the queue it seeds is
    // [header1.hash, header2.hash] — header1 is batch.head, and is the one truncated below.
    val firstSend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val firstReqId = firstSend.message.underlyingMsg match
      case ETHPackets.GetReceipts70(reqId, firstIdx, hashes) =>
        firstIdx shouldBe 0L
        hashes shouldBe Seq(header1.hash.value, header2.hash.value)
        reqId
      case other => fail(s"expected GetReceipts70, got $other")

    // Peer truncates mid-header1 — 2 of its 3 receipts, lastBlockIncomplete=true — and never even attempts
    // header2. This is what pushes header2 ("remaining") in front of header1's buffered partial in the old code.
    prhAdapter ! PeerEvent.MessageFromPeer(
      receipts70(firstReqId, lastBlockIncomplete = true, Seq(Seq(r0, r1))),
      peerId
    )

    // Round 2: whichever order the retry lands in, header2 must appear. This is a NEW GetReceipts70 —
    // requestReceipts spawns a fresh PeerRequestHandler per request, which is a one-shot actor that subscribes
    // (and stops) once — so round 2 needs its own freshly-captured adapter, not the round-1 one above.
    val secondSend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val (secondReqId, secondHashes) = secondSend.message.underlyingMsg match
      case ETHPackets.GetReceipts70(reqId, _, hashes) =>
        hashes.toSet shouldBe Set(header1.hash.value, header2.hash.value)
        (reqId, hashes)
      case other => fail(s"expected a second GetReceipts70, got $other")

    // Round 1's now-finished PeerRequestHandler unsubscribes (UnsubscribeAllCmd) before round 2's handler
    // subscribes, so the next 2 SubscribeCmds are no longer guaranteed to be the very next 2 messages on this
    // probe — collect messages until 2 SubscribeCmds are found, ignoring anything else interleaved.
    val prhSubs2 = collectSubscribes(peerEventBus, count = 2)
    val prhAdapter2: TypedActorRef[PeerEvent] = prhSubs2
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
            if codes.contains(Codes.ReceiptsCode) && pid == peerId =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier(ReceiptsCode) SubscribeCmd among: $prhSubs2"))

    // Peer answers fully this time: header2's single receipt, and header1's receipts FRESH from index 0 (it was
    // never told to resume header1, wherever header1 landed in this batch) — all 3 receipts, not a resumed 1.
    val secondBlocks = secondHashes.map(h => if h == header1.hash.value then header1Receipts else header2Receipts)
    prhAdapter2 ! PeerEvent.MessageFromPeer(
      receipts70(secondReqId, lastBlockIncomplete = false, secondBlocks),
      peerId
    )

    // Fixed code: header1 stores exactly its real 3 receipts (no duplication), the receiptsRoot check passes, and
    // no third round is needed. Buggy code: the stale 2-receipt buffer is prepended to the fresh 3, the resulting
    // 5-receipt list fails the receiptsRoot check, header1 is re-queued, and the (blameless) peer is blacklisted —
    // this `eventually` never observes the store and times out.
    eventually(timeout(3.seconds), interval(50.millis)) {
      storage.blockchainReader.getReceiptsByHash(header1.hash) shouldBe Some(header1Receipts)
    }
    storage.blockchainReader.getReceiptsByHash(header2.hash) shouldBe Some(header2Receipts)

    testKit.stop(downloader)
  }

  // ── Defect 4 (#33): backfill body cursor could skip past a gap after a crash ───────────────────────
  //
  // putBackfillBestBody used to record the HIGHEST block number just stored, not "everything at or below this is
  // on disk". Bodies are fetched by several peers concurrently and a failed batch is re-queued (7b7a61708), so
  // batches complete out of order: a higher block's body can land before a lower one that is still in flight.
  // findBestStoredHeader's restart rescan trusts the cursor as an unconditional floor (`i > bodyFloor` is the
  // only condition that triggers a presence check), so if the process "crashes" before the lower block's retry
  // completes, that gap was never re-queued on the next startup — the body was lost for good.
  it should "not lose a lower block's body to a gap after a crash, when a higher block's body lands first" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    // handleBodies now checks a delivered body against its header (#18/#C) — headerMatching gives each header a
    // transactionsRoot/ommersHash that actually match the empty BlockBody used below, so this test still isolates
    // #33's cursor-contiguity concern rather than tripping the new body-mismatch rejection path.
    val chain = BlockHelpers.generateChain(2, BlockHelpers.genesis)
    val emptyBody = BlockBody(Nil, Nil)
    val header1: BlockHeader =
      headerMatching(chain(0).header, emptyBody) // its body is the one still "in flight" when the crash happens
    val header2: BlockHeader = headerMatching(chain(1).header, emptyBody) // its body lands first

    storage.blockchainWriter
      .storeBlockHeader(header1)
      .and(storage.blockchainWriter.storeBlockHeader(header2))
      .and(storage.blockchainWriter.storeReceipts(header1.hash, Seq.empty))
      .and(storage.blockchainWriter.storeReceipts(header2.hash, Seq.empty))
      .commit()
    appStateStorage.putBackfillBestHeader(BigInt(2)).commit()

    def mkPeer(id: PeerId): Peer =
      Peer(id, new InetSocketAddress("127.0.0.1", 0), TestProbe(id.value).ref, incomingConnection = false)
    def mkInfo: PeerInfo =
      val status = RemoteStatus(
        Capability.ETH68,
        1,
        ChainWeight.totalDifficultyOnly(1),
        ByteString("best-hash"),
        ByteString("genesis-hash")
      )
      PeerInfo(
        status,
        forkAccepted = true,
        chainWeight = status.chainWeight,
        maxBlockNumber = BigInt(2),
        bestBlockHash = status.bestHash
      )

    val peer1Id = PeerId("body-peer-1")
    val peer2Id = PeerId("body-peer-2")
    val peer1 = mkPeer(peer1Id)
    val peer2 = mkPeer(peer2Id)

    // blockBodiesPerRequest=1 so each peer's batch is exactly one hash — this is what lets one block's body be
    // answered while the other is still outstanding, instead of both landing in a single reply.
    val splitSyncConfig = defaultSyncConfig.copy(blockBodiesPerRequest = 1)

    val downloader1: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = splitSyncConfig,
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4
        ),
        s"chain-downloader-gap-crash-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer1 -> mkInfo, peer2 -> mkInfo))

    val peerAddSubs = (1 to 2).map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    peerAddSubs.map(_.to).toSet shouldBe Set(
      PeerDisconnectedClassifier(PeerSelector.WithId(peer1Id)),
      PeerDisconnectedClassifier(PeerSelector.WithId(peer2Id))
    )

    downloader1 ! ChainDownloader.Start(BigInt(2))
    downloader1 ! ChainDownloader.BoostConcurrency(4)

    // Two GetBlockBodies requests go out, one hash each, one per peer.
    val sends = (1 to 2).map(_ => networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds))
    val sendForHeader2 = sends
      .find(_.message.underlyingMsg match
        case ETHPackets.GetBlockBodies(_, hashes) => hashes == Seq(header2.hash.value)
        case _                                    => false
      )
      .getOrElse(fail(s"no GetBlockBodies for header2 among: $sends"))
    sends
      .find(_.message.underlyingMsg match
        case ETHPackets.GetBlockBodies(_, hashes) => hashes == Seq(header1.hash.value)
        case _                                    => false
      )
      .getOrElse(fail(s"no GetBlockBodies for header1 among: $sends"))

    val reqIdForHeader2 = sendForHeader2.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(reqId, _) => reqId
      case other                               => fail(s"expected GetBlockBodies, got $other")

    val prhSubs = (1 to 4).map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    def messageAdapterFor(pid: PeerId): TypedActorRef[PeerEvent] = prhSubs
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(p)), ref)
            if codes.contains(Codes.BlockBodiesCode) && p == pid =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier(BlockBodiesCode) SubscribeCmd for $pid among: $prhSubs"))

    // header2's body lands; header1's request is left unanswered — simulating it still being in flight when the
    // crash below happens.
    messageAdapterFor(sendForHeader2.peerId) ! PeerEvent.MessageFromPeer(
      ETHPackets.BlockBodies(reqIdForHeader2, Seq(BlockBody(Nil, Nil))),
      sendForHeader2.peerId
    )

    eventually(timeout(3.seconds), interval(50.millis)) {
      storage.blockchainReader.getBlockBodyByHash(header2.hash) shouldBe Some(BlockBody(Nil, Nil))
    }
    // The crux of #33: the cursor must still reflect the true contiguous prefix (nothing — header1 is still
    // missing), not the highest block a batch happened to store.
    appStateStorage.getBackfillBestBody() shouldBe BigInt(0)

    // "Crash": the in-memory downloader (and its outstanding header1 request) is gone; only storage and the
    // cursor survive, exactly as they would across a process restart.
    testKit.stop(downloader1)

    val networkPeerManager2 = TestProbe()
    val peerEventBus2 = TestProbe()
    val replyToProbe2 = TestProbe()
    val downloader2: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager2.ref,
          peerEventBus = peerEventBus2.ref,
          syncConfig = splitSyncConfig,
          replyTo = replyToProbe2.ref,
          maxConcurrentRequests = 4
        ),
        s"chain-downloader-gap-crash-restart-${System.nanoTime()}"
      )

    val handshakeReq2 = networkPeerManager2.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq2.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer1 -> mkInfo))
    peerEventBus2.expectMsgType[SubscribeCmd](5.seconds) // peer registration

    downloader2 ! ChainDownloader.Start(BigInt(2))
    downloader2 ! ChainDownloader.BoostConcurrency(4)

    // Fixed code: the cursor stayed at 0, so findBestStoredHeader's rescan re-queues header1 and this request
    // goes out. Buggy code: the cursor was wrongly advanced to 2, bodyFloor excludes both blocks from the
    // rescan, bodiesQueue stays empty, and checkCompletion declares the backfill done instead — this never
    // arrives.
    val restartSend = networkPeerManager2.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    restartSend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) => hashes shouldBe Seq(header1.hash.value)
      case other                                => fail(s"expected a re-issued GetBlockBodies for header1, got $other")

    testKit.stop(downloader2)
  }

  // ── Defect 5 (#C): ChainDownloader.handleBodies stored a peer's body under a requested hash unconditionally ──
  //
  // Regular sync validates a fetched body against its header before it reaches storage
  // (BlockFetcherState.validateBodies -> blockValidator.validateHeaderAndBody, checking transactionsRoot and
  // ommersHash). The SNAP backfill path did not: handleBodies stored every (hash, body) pair from
  // requestedHashes.zip(bodies) via blockchainWriter.storeBlockBody unconditionally. A reply is matched to the
  // request by position, so a peer that sends a body for the wrong block (or a corrupted one) would land under
  // whatever hash it was requested against. Fixed the same way receipts were (e158fdf8b): each body is checked
  // with StdBlockValidator.validateHeaderAndBody (the same call regular sync makes) before it is stored; storing
  // stops at the first mismatch, and everything from there onward is re-queued and the peer blacklisted.

  it should "store a batch of bodies that all match their headers" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    val chain = BlockHelpers.generateChain(2, BlockHelpers.genesis)
    val body1 = BlockBody(Nil, Nil)
    val body2 = BlockBody(List(signedTx(ByteString("valid-batch-h2"))), Nil)
    val header1: BlockHeader = headerMatching(chain(0).header, body1)
    val header2: BlockHeader = headerMatching(chain(1).header, body2)

    storage.blockchainWriter
      .storeBlockHeader(header1)
      .and(storage.blockchainWriter.storeBlockHeader(header2))
      .and(storage.blockchainWriter.storeReceipts(header1.hash, Seq.empty))
      .and(storage.blockchainWriter.storeReceipts(header2.hash, Seq.empty))
      .commit()
    appStateStorage.putBackfillBestHeader(BigInt(2)).commit()

    val peerId = PeerId("valid-bodies-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus = RemoteStatus(
      Capability.ETH68,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(2),
      bestBlockHash = peerStatus.bestHash
    )

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = defaultSyncConfig,
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4
        ),
        s"chain-downloader-valid-bodies-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))
    val peerAddSub = peerEventBus.expectMsgType[SubscribeCmd](5.seconds)
    peerAddSub.to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peerId))

    downloader ! ChainDownloader.Start(BigInt(2))
    downloader ! ChainDownloader.BoostConcurrency(4)

    val prhSubs = (1 to 2).map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    val prhAdapter: TypedActorRef[PeerEvent] = prhSubs
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
            if codes.contains(Codes.BlockBodiesCode) && pid == peerId =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier(BlockBodiesCode) SubscribeCmd among: $prhSubs"))

    val sendCmd = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val (reqId, hashes) = sendCmd.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(reqId, hashes) =>
        hashes.toSet shouldBe Set(header1.hash.value, header2.hash.value)
        (reqId, hashes)
      case other => fail(s"expected GetBlockBodies, got $other")

    val bodiesInOrder = hashes.map(h => if h == header1.hash.value then body1 else body2)
    prhAdapter ! PeerEvent.MessageFromPeer(ETHPackets.BlockBodies(reqId, bodiesInOrder), peerId)

    eventually(timeout(3.seconds), interval(50.millis)) {
      storage.blockchainReader.getBlockBodyByHash(header1.hash) shouldBe Some(body1)
    }
    storage.blockchainReader.getBlockBodyByHash(header2.hash) shouldBe Some(body2)
    // Both headers' bodies and (pre-stored) receipts are now present and bestHeaderNumber has reached target, so
    // checkCompletion declares the backfill done and clears the backfill cursors (#1169) — that's the correct,
    // existing behavior for a genuinely finished backfill, not something this test should fight. Completion,
    // observed via the Done reply, is the right proof that the batch was accepted without any reject/re-queue.
    replyToProbe.expectMsg(3.seconds, ChainDownloader.Done)

    testKit.stop(downloader)
  }

  it should "reject a body that does not match its header, re-queue it, and blacklist the peer" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    val emptyBody = BlockBody(Nil, Nil)
    val header: BlockHeader = headerMatching(BlockHelpers.generateBlock(BlockHelpers.genesis).header, emptyBody)

    storage.blockchainWriter
      .storeBlockHeader(header)
      .and(storage.blockchainWriter.storeReceipts(header.hash, Seq.empty))
      .commit()
    appStateStorage.putBackfillBestHeader(BigInt(1)).commit()

    val peerId = PeerId("wrong-body-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus = RemoteStatus(
      Capability.ETH68,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(1),
      bestBlockHash = peerStatus.bestHash
    )

    // RequestFailed / rejection both blacklist the peer, and with only one handshaked peer the re-dispatch of the
    // re-queued hash can only happen once that blacklist window expires. Shrink it (matches "Defect 2"'s pattern).
    val fastBlacklistSyncConfig = defaultSyncConfig.copy(blacklistDuration = 50.millis)
    val recordingBlacklist = new RecordingBlacklist

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = fastBlacklistSyncConfig,
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4,
          blacklist = recordingBlacklist
        ),
        s"chain-downloader-wrong-body-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))
    val peerAddSub = peerEventBus.expectMsgType[SubscribeCmd](5.seconds)
    peerAddSub.to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peerId))

    downloader ! ChainDownloader.Start(BigInt(1))
    downloader ! ChainDownloader.BoostConcurrency(4)

    val prhSubs = (1 to 2).map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    val prhAdapter: TypedActorRef[PeerEvent] = prhSubs
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
            if codes.contains(Codes.BlockBodiesCode) && pid == peerId =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier(BlockBodiesCode) SubscribeCmd among: $prhSubs"))

    val firstSend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val reqId = firstSend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(reqId, hashes) =>
        hashes shouldBe Seq(header.hash.value)
        reqId
      case other => fail(s"expected GetBlockBodies, got $other")

    // Doesn't hash to header's (empty-body) transactionsRoot, and there is no OTHER requested hash left to try it
    // against (a single-hash batch) — matchOrderedSubsequence's "matches no remaining requested block" case.
    val wrongBody = BlockBody(List(signedTx(ByteString("wrong"))), Nil)
    prhAdapter ! PeerEvent.MessageFromPeer(ETHPackets.BlockBodies(reqId, Seq(wrongBody)), peerId)

    // Forge's review: the reject path must be directly asserted (isBlacklisted + the specific reason), not just
    // inferred from a later retry. addedReasons is a permanent log, unaffected by the 50ms entry later expiring.
    eventually(timeout(3.seconds), interval(50.millis)) {
      recordingBlacklist.addedReasons should not be empty
    }
    recordingBlacklist.addedReasons.map(_._1) shouldBe Vector(peerId)
    recordingBlacklist.addedReasons.head._2 match
      case InvalidBodies(knownHashes, _) =>
        knownHashes shouldBe Seq(s"0x${header.hash.toArray.map("%02x".format(_)).mkString}")
      case other => fail(s"expected InvalidBodies, got $other")

    // Once the peer's blacklist lapses, the block is requested again rather than marked done.
    val again = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    again.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) => hashes shouldBe Seq(header.hash.value)
      case other                                => fail(s"expected the block's body to be requested again, got $other")

    storage.blockchainReader.getBlockBodyByHash(header.hash) shouldBe None

    testKit.stop(downloader)
  }

  it should "reject a 3-item body under a Shanghai header with the empty withdrawalsRoot, then store the real one and advance" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    // CQ-020-07 review: such a body passes the root check (an absent list hashes like an empty one). Stored, it would
    // fail bodyStoredFor's shape check on every scan and be fetched again forever, the cursor never passing it.
    val emptyBody = BlockBody(Nil, Nil, withdrawals = Some(Nil))
    val header: BlockHeader = headerMatching(BlockHelpers.generateBlock(BlockHelpers.genesis).header, emptyBody)
      .copy(extraFields = HefPostShanghai(baseFee = BigInt(7), withdrawalsRoot = BlockHeader.EmptyMpt))

    storage.blockchainWriter
      .storeBlockHeader(header)
      .and(storage.blockchainWriter.storeReceipts(header.hash, Seq.empty))
      .commit()
    appStateStorage.putBackfillBestHeader(BigInt(1)).commit()

    val peerId = PeerId("three-item-body-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus = RemoteStatus(
      Capability.ETH68,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(1),
      bestBlockHash = peerStatus.bestHash
    )

    // RequestFailed / rejection both blacklist the peer, and with only one handshaked peer the re-dispatch of the
    // re-queued hash can only happen once that blacklist window expires. Shrink it (matches "Defect 2"'s pattern).
    val fastBlacklistSyncConfig = defaultSyncConfig.copy(blacklistDuration = 50.millis)
    val recordingBlacklist = new RecordingBlacklist

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = fastBlacklistSyncConfig,
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4,
          blacklist = recordingBlacklist
        ),
        s"chain-downloader-three-item-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))
    val peerAddSub = peerEventBus.expectMsgType[SubscribeCmd](5.seconds)
    peerAddSub.to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peerId))

    downloader ! ChainDownloader.Start(BigInt(1))
    downloader ! ChainDownloader.BoostConcurrency(4)

    val prhSubs = (1 to 2).map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    val prhAdapter: TypedActorRef[PeerEvent] = prhSubs
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
            if codes.contains(Codes.BlockBodiesCode) && pid == peerId =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier(BlockBodiesCode) SubscribeCmd among: $prhSubs"))

    val firstSend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val reqId = firstSend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(reqId, hashes) =>
        hashes shouldBe Seq(header.hash.value)
        reqId
      case other => fail(s"expected GetBlockBodies, got $other")

    val wrongBody = BlockBody(Nil, Nil) // withdrawals = None: the 3-item body
    prhAdapter ! PeerEvent.MessageFromPeer(ETHPackets.BlockBodies(reqId, Seq(wrongBody)), peerId)

    // Forge's review: the reject path must be directly asserted (isBlacklisted + the specific reason), not just
    // inferred from a later retry. addedReasons is a permanent log, unaffected by the 50ms entry later expiring.
    eventually(timeout(3.seconds), interval(50.millis)) {
      recordingBlacklist.addedReasons should not be empty
    }
    recordingBlacklist.addedReasons.map(_._1) shouldBe Vector(peerId)
    recordingBlacklist.addedReasons.head._2 match
      case InvalidBodies(knownHashes, _) =>
        knownHashes shouldBe Seq(s"0x${header.hash.toArray.map("%02x".format(_)).mkString}")
      case other => fail(s"expected InvalidBodies, got $other")

    // Once the peer's blacklist lapses, the block is requested again rather than marked done.
    val again = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val reqId2 = again.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(id, hashes) =>
        hashes shouldBe Seq(header.hash.value)
        id
      case other => fail(s"expected the block's body to be requested again, got $other")
    storage.blockchainReader.getBlockBodyByHash(header.hash) shouldBe None // the 3-item body was never stored

    // The re-request runs in a fresh PeerRequestHandler: answer through its adapter. The real (4-item) body is stored
    // and the cursor passes the block: not stuck.
    val secondAdapter: TypedActorRef[PeerEvent] = Iterator
      .continually(peerEventBus.receiveOne(5.seconds))
      .map(msg => Option(msg).getOrElse(fail("no subscribe from the re-request's PeerRequestHandler")).asMatchable)
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
            if codes.contains(Codes.BlockBodiesCode) && pid == peerId && ref != prhAdapter =>
          ref
      }
      .get
    secondAdapter ! PeerEvent.MessageFromPeer(ETHPackets.BlockBodies(reqId2, Seq(emptyBody)), peerId)
    eventually(timeout(3.seconds), interval(50.millis)) {
      storage.blockchainReader.getBlockBodyByHash(header.hash) shouldBe Some(emptyBody)
      appStateStorage.getBackfillBestBody() shouldBe BigInt(1)
    }

    testKit.stop(downloader)
  }

  it should "store the rest and re-queue (without blacklisting) a peer that skips a middle block it lacks" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()
    val recordingBlacklist = new RecordingBlacklist

    val chain = BlockHelpers.generateChain(3, BlockHelpers.genesis)
    val body1 = BlockBody(Nil, Nil)
    val body2 = BlockBody(List(signedTx(ByteString("h2"))), Nil)
    val body3 = BlockBody(List(signedTx(ByteString("h3"))), Nil)
    val header1: BlockHeader = headerMatching(chain(0).header, body1)
    val header2: BlockHeader = headerMatching(chain(1).header, body2)
    val header3: BlockHeader = headerMatching(chain(2).header, body3)

    storage.blockchainWriter
      .storeBlockHeader(header1)
      .and(storage.blockchainWriter.storeBlockHeader(header2))
      .and(storage.blockchainWriter.storeBlockHeader(header3))
      .and(storage.blockchainWriter.storeReceipts(header1.hash, Seq.empty))
      .and(storage.blockchainWriter.storeReceipts(header2.hash, Seq.empty))
      .and(storage.blockchainWriter.storeReceipts(header3.hash, Seq.empty))
      .commit()
    appStateStorage.putBackfillBestHeader(BigInt(3)).commit()

    val peerId = PeerId("skip-middle-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus = RemoteStatus(
      Capability.ETH68,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(3),
      bestBlockHash = peerStatus.bestHash
    )

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = defaultSyncConfig,
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4,
          blacklist = recordingBlacklist
        ),
        s"chain-downloader-skip-middle-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))
    val peerAddSub = peerEventBus.expectMsgType[SubscribeCmd](5.seconds)
    peerAddSub.to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peerId))

    downloader ! ChainDownloader.Start(BigInt(3))
    downloader ! ChainDownloader.BoostConcurrency(4)

    val prhSubs = (1 to 2).map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    val prhAdapter: TypedActorRef[PeerEvent] = prhSubs
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
            if codes.contains(Codes.BlockBodiesCode) && pid == peerId =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier(BlockBodiesCode) SubscribeCmd among: $prhSubs"))

    val firstSend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val (reqId, hashes) = firstSend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(reqId, hashes) =>
        hashes shouldBe Seq(header1.hash.value, header2.hash.value, header3.hash.value)
        (reqId, hashes)
      case other => fail(s"expected GetBlockBodies, got $other")
    hashes.size shouldBe 3 // sanity: this test is only meaningful with header2 genuinely in the middle

    // The peer honestly lacks header2's body — go-ethereum's ServiceGetBlockBodiesQuery `continue`s past a
    // missing entry rather than padding the response, so this reply has 2 bodies for 3 requested hashes.
    prhAdapter ! PeerEvent.MessageFromPeer(ETHPackets.BlockBodies(reqId, Seq(body1, body3)), peerId)

    eventually(timeout(3.seconds), interval(50.millis)) {
      storage.blockchainReader.getBlockBodyByHash(header1.hash) shouldBe Some(body1)
      storage.blockchainReader.getBlockBodyByHash(header3.hash) shouldBe Some(body3)
    }

    // Only header2 — the one genuinely skipped — is re-requested.
    val retrySend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    retrySend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, retryHashes) => retryHashes shouldBe Seq(header2.hash.value)
      case other => fail(s"expected a re-issued GetBlockBodies for header2 only, got $other")

    // The peer answered honestly (it just didn't have header2) — it must never be blacklisted for that.
    recordingBlacklist.addedReasons shouldBe empty
    recordingBlacklist.isBlacklisted(peerId) shouldBe false

    testKit.stop(downloader)
  }

  it should "store only the leading prefix of a batch when a later body does not match its header" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    val chain = BlockHelpers.generateChain(2, BlockHelpers.genesis)
    val correctBody1 = BlockBody(Nil, Nil)
    val correctBody2 = BlockBody(List(signedTx(ByteString("mid-batch-h2"))), Nil)
    val header1: BlockHeader = headerMatching(chain(0).header, correctBody1)
    val header2: BlockHeader = headerMatching(chain(1).header, correctBody2)

    storage.blockchainWriter
      .storeBlockHeader(header1)
      .and(storage.blockchainWriter.storeBlockHeader(header2))
      .and(storage.blockchainWriter.storeReceipts(header1.hash, Seq.empty))
      .and(storage.blockchainWriter.storeReceipts(header2.hash, Seq.empty))
      .commit()
    appStateStorage.putBackfillBestHeader(BigInt(2)).commit()

    val peerId = PeerId("mid-batch-mismatch-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus = RemoteStatus(
      Capability.ETH68,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(2),
      bestBlockHash = peerStatus.bestHash
    )

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          // Short blacklist so the retry (the whole point of this test) lands well inside the 5-second
          // expectMsgType window below — matches the "Defect 2" / receipts-reject tests' pattern.
          syncConfig = defaultSyncConfig.copy(blacklistDuration = 50.millis),
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4
        ),
        s"chain-downloader-mid-batch-mismatch-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))
    val peerAddSub = peerEventBus.expectMsgType[SubscribeCmd](5.seconds)
    peerAddSub.to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peerId))

    downloader ! ChainDownloader.Start(BigInt(2))
    downloader ! ChainDownloader.BoostConcurrency(4)

    val prhSubs = (1 to 2).map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    val prhAdapter: TypedActorRef[PeerEvent] = prhSubs
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
            if codes.contains(Codes.BlockBodiesCode) && pid == peerId =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier(BlockBodiesCode) SubscribeCmd among: $prhSubs"))

    val firstSend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val (reqId, hashes) = firstSend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(reqId, hashes) =>
        hashes.toSet shouldBe Set(header1.hash.value, header2.hash.value)
        (reqId, hashes)
      case other => fail(s"expected GetBlockBodies, got $other")

    // Whichever hash lands first in this batch gets its real (matching) body and must be stored; whichever lands
    // second gets a body that does NOT match its header and must be rejected — this is what "stores only the
    // leading prefix" means, independent of which literal header the queue happens to put first (findBestStoredHeader's
    // rescan order is not this test's concern — see #33's follow-up on that ordering).
    val firstHash = hashes.head
    val secondHash = hashes(1)
    val bodyForFirst = if firstHash == header1.hash.value then correctBody1 else correctBody2
    val wrongBody = BlockBody(List(signedTx(ByteString("mid-batch-wrong"))), Nil)
    prhAdapter ! PeerEvent.MessageFromPeer(ETHPackets.BlockBodies(reqId, Seq(bodyForFirst, wrongBody)), peerId)

    eventually(timeout(3.seconds), interval(50.millis)) {
      storage.blockchainReader.getBlockBodyByHash(BlockHash(firstHash)) shouldBe Some(bodyForFirst)
    }
    storage.blockchainReader.getBlockBodyByHash(BlockHash(secondHash)) shouldBe None

    // Only the second hash is re-requested — the first already landed and must not be asked for again.
    val retrySend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    retrySend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, retryHashes) => retryHashes shouldBe Seq(secondHash)
      case other => fail(s"expected a re-issued GetBlockBodies for the second hash only, got $other")

    testKit.stop(downloader)
  }

  // ── Defect 6 (#33 follow-up): a single advanceBodyCursor/advanceReceiptCursor call was unbounded ──────────
  //
  // Forge's ETC review of #33 (b4b2a50b8): findBestStoredHeader's rebuild queued missing blocks highest-first, so
  // the lowest missing block was dispatched LAST. Nothing could advance the cursor until it landed, and once it
  // did, a single advanceBodyCursor call could have an unboundedly long already-stored run to walk in one actor
  // message — on ETC mainnet (~25M blocks), estimated at ~75M reads, minutes warm / 1-2h cold after a restart deep
  // into a backfill. Fixed two ways: the rescan now queues ascending (proven by the reordered assertions in the
  // eth/70 test above), and each cursor-advance call is separately capped at `cursorScanCap` blocks (and never
  // past `targetBlock`) regardless of dispatch order, so a store can never trigger an unbounded synchronous scan.
  it should "advance the body cursor by at most cursorScanCap per call, reaching the end over repeated calls" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    val cap = 3L
    val emptyBody = BlockBody(Nil, Nil)
    val chain = BlockHelpers.generateChain(10, BlockHelpers.genesis)
    val headers = chain.map(b => headerMatching(b.header, emptyBody))

    // Headers 1-10 and receipts 1-10 (empty) are all already on disk; bodies 1-6 are too — only 7-10 are missing,
    // so the rescan queues just those four, ascending. The cursor itself is never touched here, so it starts at 0.
    headers
      .map(h => storage.blockchainWriter.storeBlockHeader(h))
      .reduce(_.and(_))
      .and(headers.map(h => storage.blockchainWriter.storeReceipts(h.hash, Seq.empty)).reduce(_.and(_)))
      .and(headers.take(6).map(h => storage.blockchainWriter.storeBlockBody(h.hash, emptyBody)).reduce(_.and(_)))
      .commit()
    appStateStorage.putBackfillBestHeader(BigInt(10)).commit()

    val peerId = PeerId("cap-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus = RemoteStatus(
      Capability.ETH68,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(10),
      bestBlockHash = peerStatus.bestHash
    )

    // targetBlock (10) matches the highest stored header exactly, so bestHeaderNumber >= targetBlock already —
    // no GetBlockHeaders is ever dispatched, keeping this a single-peer, bodies-only flow. blockBodiesPerRequest=1
    // so each round below is exactly one hash, under this test's full control.
    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = defaultSyncConfig.copy(blockBodiesPerRequest = 1),
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4,
          cursorScanCap = cap
        ),
        s"chain-downloader-cursor-cap-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))
    val peerAddSub = peerEventBus.expectMsgType[SubscribeCmd](5.seconds)
    peerAddSub.to shouldBe PeerDisconnectedClassifier(PeerSelector.WithId(peerId))

    downloader ! ChainDownloader.Start(BigInt(10))
    downloader ! ChainDownloader.BoostConcurrency(4)

    // Delivers the response for the next expected single-hash GetBlockBodies request, then waits for the cursor
    // itself to reach `expectedCursor`.
    //
    // advanceBodyCursor() commits SEPARATELY from, and strictly after, the body's own storeBlockBody commit —
    // both inside the same synchronous handleBodies call, but two distinct DataSourceBatchUpdate.commit()s. Waiting
    // only on the body (as this helper originally did, returning the cursor read immediately afterward for the
    // caller to assert on) is necessary but not sufficient: under scheduling pressure the test thread can observe
    // the first commit and read the cursor before the second one lands, seeing a stale value. This is exactly the
    // flake reported against 039aa6909/0d72ecc61 (cursor read back as 0 instead of 3) when the full suite ran
    // repeated back-to-back under heavy sbt/JVM load — reproduced on both the pre- and post-ordered-matching code,
    // confirming it's a test-synchronization gap, not a production defect. Fixed by polling the cursor itself in
    // its own eventually, matching every other assertion in this file that depends on a specific persisted value.
    def deliverNextBodyAndAwaitCursor(expectedHash: ByteString, expectedCursor: BigInt): Unit =
      val send = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
      val reqId = send.message.underlyingMsg match
        case ETHPackets.GetBlockBodies(reqId, hashes) =>
          hashes shouldBe Seq(expectedHash)
          reqId
        case other => fail(s"expected a single-hash GetBlockBodies, got $other")
      val subs = collectSubscribes(peerEventBus, count = 2)
      val adapter: TypedActorRef[PeerEvent] = subs
        .collectFirst {
          case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
              if codes.contains(Codes.BlockBodiesCode) && pid == peerId =>
            ref
        }
        .getOrElse(fail(s"no MessageClassifier(BlockBodiesCode) SubscribeCmd among: $subs"))
      adapter ! PeerEvent.MessageFromPeer(ETHPackets.BlockBodies(reqId, Seq(emptyBody)), peerId)
      eventually(timeout(3.seconds), interval(50.millis)) {
        storage.blockchainReader.getBlockBodyByHash(BlockHash(expectedHash)) shouldBe Some(emptyBody)
      }
      eventually(timeout(3.seconds), interval(50.millis)) {
        appStateStorage.getBackfillBestBody() shouldBe expectedCursor
      }

    // Round 1: delivering block 7's body lets the scan start from cursor+1=1, but it stops at the cap (3) even
    // though blocks 1-6 are ALL already contiguously present — proving one call never advances by more than the cap.
    deliverNextBodyAndAwaitCursor(headers(6).hash.value, BigInt(3))
    // Round 2: resumes from where round 1 stopped and is capped again.
    deliverNextBodyAndAwaitCursor(headers(7).hash.value, BigInt(6))
    // Round 3: with only 2 blocks (9, 10) left below cursorScanCap's next window (6+3=9), delivering block 9's body
    // lets the scan reach 9 (block 10 is requested and delivered separately below, then proven via the Done reply
    // rather than a direct cursor read — #1169's completion path seeds the cursor at bestHeaderNumber, but reading
    // it here would race the same way this helper used to before the Done message is observed).
    deliverNextBodyAndAwaitCursor(headers(8).hash.value, BigInt(9))
    val bodySend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val lastReqId = bodySend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(reqId, hashes) =>
        hashes shouldBe Seq(headers(9).hash.value)
        reqId
      case other => fail(s"expected the final single-hash GetBlockBodies, got $other")
    val lastSubs = collectSubscribes(peerEventBus, count = 2)
    val lastAdapter: TypedActorRef[PeerEvent] = lastSubs
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(pid)), ref)
            if codes.contains(Codes.BlockBodiesCode) && pid == peerId =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier(BlockBodiesCode) SubscribeCmd among: $lastSubs"))
    lastAdapter ! PeerEvent.MessageFromPeer(ETHPackets.BlockBodies(lastReqId, Seq(emptyBody)), peerId)
    replyToProbe.expectMsg(3.seconds, ChainDownloader.Done)

    testKit.stop(downloader)
  }

  // ── Defect 7 (#33 follow-up, performance bug found by Forge's ETC review): a completed backfill's cursors were
  // deleted, so a later UpdateTarget (SNAPSyncController keeps the downloader alive after Done and can route a
  // pivot refresh to it) re-walked the ENTIRE already-backfilled range from findBestStoredHeader's rebuild scan —
  // on ETC mainnet, potentially the whole ~25M-block chain, every single pivot refresh.
  // spec 018 C9 d6 (B-552): the batch of the last cursor records history.earliest, and the node's held range, which
  // every eth/69+ Status and BlockRangeUpdate reads, moves from P + 1 to 0 with it. Without it a node whose backfill
  // ended keeps advertising that it holds nothing below its pivot.
  it should "record history.earliest in the last cursor's batch and refresh the held range" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    val emptyBody = BlockBody(Nil, Nil)
    val headers = BlockHelpers.generateChain(2, BlockHelpers.genesis).map(b => headerMatching(b.header, emptyBody))
    headers
      .map(h => storage.blockchainWriter.storeBlockHeader(h))
      .reduce(_.and(_))
      .and(storage.blockchainWriter.storeBlockBody(headers(0).hash, emptyBody))
      .and(storage.blockchainWriter.storeBlockBody(headers(1).hash, emptyBody))
      .and(storage.blockchainWriter.storeReceipts(headers(0).hash, Seq.empty))
      .and(storage.blockchainWriter.storeReceipts(headers(1).hash, Seq.empty))
      .commit()
    appStateStorage.putBackfillBestHeader(BigInt(2)).commit()
    // a SNAP hand-off at 2: the node holds from 3 until the backfill below it ends
    appStateStorage.putSnapSyncPivotBlock(BigInt(2)).and(appStateStorage.snapSyncDone()).commit()
    appStateStorage.historyRange.refresh().lowestHeld shouldBe BigInt(3)

    val peerId = PeerId("history-earliest-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus =
      RemoteStatus(Capability.ETH68, 1, ChainWeight.totalDifficultyOnly(1), ByteString("best"), ByteString("genesis"))
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(2),
      bestBlockHash = peerStatus.bestHash
    )
    val downloader: TypedActorRef[ChainDownloader.Command] = testKit.spawn(
      ChainDownloader(
        headerChainCheck = HeaderChainCheck.LinkOnly,
        blockchainReader = storage.blockchainReader,
        blockchainWriter = storage.blockchainWriter,
        appStateStorage = appStateStorage,
        networkPeerManager = networkPeerManager.ref,
        peerEventBus = peerEventBus.ref,
        syncConfig = defaultSyncConfig,
        replyTo = replyToProbe.ref,
        maxConcurrentRequests = 4
      ),
      s"chain-downloader-history-earliest-${System.nanoTime()}"
    )
    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))
    peerEventBus.expectMsgType[SubscribeCmd](5.seconds)

    appStateStorage.getHistoryEarliest() shouldBe None
    downloader ! ChainDownloader.Start(BigInt(2))
    downloader ! ChainDownloader.BoostConcurrency(4)
    replyToProbe.expectMsg(3.seconds, ChainDownloader.Done)

    appStateStorage.getHistoryEarliest() shouldBe Some(BigInt(0))
    appStateStorage.historyRange.current.lowestHeld shouldBe BigInt(0)
    testKit.stop(downloader)
  }

  it should "not re-walk blocks at or below a completed target when UpdateTarget arrives after Done" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    val emptyBody = BlockBody(Nil, Nil)
    val chain = BlockHelpers.generateChain(5, BlockHelpers.genesis)
    val headers = chain.map(b => headerMatching(b.header, emptyBody))

    // All 5 headers exist from the start (so UpdateTarget's binary search can find 3-5 without a fetch — this
    // test is about the REBUILD's floor, not header fetching), but only blocks 1-2 have bodies/receipts: this is
    // "backfill completed to block 2, then the target grew".
    headers
      .map(h => storage.blockchainWriter.storeBlockHeader(h))
      .reduce(_.and(_))
      .and(storage.blockchainWriter.storeBlockBody(headers(0).hash, emptyBody))
      .and(storage.blockchainWriter.storeBlockBody(headers(1).hash, emptyBody))
      .and(storage.blockchainWriter.storeReceipts(headers(0).hash, Seq.empty))
      .and(storage.blockchainWriter.storeReceipts(headers(1).hash, Seq.empty))
      .commit()
    appStateStorage.putBackfillBestHeader(BigInt(2)).commit()

    val peerId = PeerId("update-after-done-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus = RemoteStatus(
      Capability.ETH68,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(5),
      bestBlockHash = peerStatus.bestHash
    )

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = defaultSyncConfig,
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4
        ),
        s"chain-downloader-update-after-done-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))
    peerEventBus.expectMsgType[SubscribeCmd](5.seconds)

    // Target (2) matches the highest header with a body/receipts already stored, so this completes with no wire
    // round-trip needed. BoostConcurrency's handler calls dispatchRequests() synchronously (matches every other
    // test in this file) rather than waiting on the real 2-second Dispatch timer.
    downloader ! ChainDownloader.Start(BigInt(2))
    downloader ! ChainDownloader.BoostConcurrency(4)
    replyToProbe.expectMsg(3.seconds, ChainDownloader.Done)

    // Forge's fix: Done seeds (doesn't delete) the header/body/receipt cursors at the completed point; only the
    // target itself is removed.
    appStateStorage.getBackfillBestHeader() shouldBe BigInt(2)
    appStateStorage.getBackfillBestBody() shouldBe BigInt(2)
    appStateStorage.getBackfillBestReceipt() shouldBe BigInt(2)
    appStateStorage.getBackfillTarget() shouldBe BigInt(0)

    // Purely to OBSERVE whether the next rebuild re-walks below the cursor: remove block 1's body directly
    // (bypassing the downloader), leaving its header untouched. A rebuild that (incorrectly) re-walked 1..best
    // would notice this and queue block 1's hash for re-fetch; a rebuild that trusts the cursor for anything at
    // or below it never looks and never queues it.
    storage.storagesInstance.storages.blockBodiesStorage.remove(headers(0).hash.value).commit()

    // SNAPSyncController keeps the downloader alive after Done and can route a later pivot refresh's UpdateTarget
    // to it (ChainDownloader ~167-172, idle()'s handler) — this is that path. Headers 3-5 already exist, so
    // findBestStoredHeader's binary search finds bestHeaderNumber=5 immediately (matching the new target) without
    // any GetBlockHeaders round-trip — isolating this test to the body/receipt cursor floor specifically.
    downloader ! ChainDownloader.UpdateTarget(BigInt(5))
    downloader ! ChainDownloader.BoostConcurrency(4) // forces a synchronous dispatch instead of the 2s timer

    // Only blocks 3-5 — genuinely new, above the completed target — are requested. Block 1 is never mentioned,
    // even though its body was just removed from storage: the rebuild trusted the seeded cursor and never
    // re-checked anything at or below it.
    val bodySend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    bodySend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(_, hashes) =>
        hashes shouldBe Seq(headers(2).hash.value, headers(3).hash.value, headers(4).hash.value)
      case other => fail(s"expected GetBlockBodies for blocks 3-5 only, got $other")

    testKit.stop(downloader)
  }

  // ── Defect 8 (forge's ETC review of 0d72ecc61): checkCompletion's condition never checked headerRequestPeers
  // (only the body/receipt in-flight maps), so Done can fire while a header request is still outstanding — here,
  // via a second, redundant header request dispatchRequests' per-peer (not per-any-outstanding) check allows to go
  // out to a different peer before the first one replies. idle()'s `case _` used to drop that reply on the floor
  // without ever clearing headerRequestPeers, permanently excluding the peer from `available` and permanently
  // occupying an inFlightCount slot. With maxConcurrentRequests=2 (matching sync.conf's real default) and the
  // OTHER peer disconnected before the next round, that leaked slot is the ONLY peer left — old code can never
  // dispatch again; fixed code clears it and completes normally.
  it should "clear a leaked header-request marker on completion so a late reply does not permanently wedge dispatch" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    val emptyBody = BlockBody(Nil, Nil)
    val chain = BlockHelpers.generateChain(2, BlockHelpers.genesis)
    // headerMatching only fixes up transactionsRoot/ommersHash to match `emptyBody`, not receiptsRoot (needed here
    // since — unlike every other test in this file — these headers go through the real handleHeaders/wire path,
    // not direct storage, so storeReceiptsAndAdvanceCursor's MptListValidator check applies too) or parentHash
    // (headerMatching changes each header's own hash, but chain(1).header.parentHash still points at chain(0)
    // .header's ORIGINAL, pre-transform hash) — both fixed up explicitly below.
    val header1: BlockHeader =
      headerMatching(chain(0).header, emptyBody).copy(receiptsRoot = receiptsRootOf(Seq.empty))
    val header2: BlockHeader =
      headerMatching(chain(1).header, emptyBody)
        .copy(parentHash = header1.hash, receiptsRoot = receiptsRootOf(Seq.empty))

    // Genesis must be on disk with a chain weight for handleHeaders' parent-hash/weight check to accept header1
    // (its parentHash points at genesis's own, unmodified hash — genesis is never passed through headerMatching).
    storage.blockchainWriter
      .storeBlockHeader(BlockHelpers.genesis.header)
      .and(storage.blockchainWriter.storeChainWeight(BlockHelpers.genesis.header.hash, ChainWeight.zero))
      .commit()

    def mkPeer(id: PeerId): Peer =
      Peer(id, new InetSocketAddress("127.0.0.1", 0), TestProbe(id.value).ref, incomingConnection = false)
    def mkInfo: PeerInfo =
      val status = RemoteStatus(
        Capability.ETH68,
        1,
        ChainWeight.totalDifficultyOnly(1),
        ByteString("best-hash"),
        ByteString("genesis-hash")
      )
      PeerInfo(
        status,
        forkAccepted = true,
        chainWeight = status.chainWeight,
        maxBlockNumber = BigInt(2),
        bestBlockHash = status.bestHash
      )

    val peer0Id = PeerId("header-race-peer-0")
    val peer1Id = PeerId("header-race-peer-1")
    val peer0 = mkPeer(peer0Id)
    val peer1 = mkPeer(peer1Id)

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = defaultSyncConfig,
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 2 // sync.conf's real default — the exact value forge's review flagged
        ),
        s"chain-downloader-header-leak-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer0 -> mkInfo, peer1 -> mkInfo))

    val peerAddSubs = (1 to 2).map(_ => peerEventBus.expectMsgType[SubscribeCmd](5.seconds))
    def disconnectAdapterFor(pid: PeerId): TypedActorRef[PeerEvent] = peerAddSubs
      .collectFirst { case SubscribeCmd(PeerDisconnectedClassifier(PeerSelector.WithId(p)), ref) if p == pid => ref }
      .getOrElse(fail(s"no PeerDisconnectedClassifier SubscribeCmd for $pid among: $peerAddSubs"))

    downloader ! ChainDownloader.Start(BigInt(1))
    downloader ! ChainDownloader.BoostConcurrency(2)
    // A second dispatch tick before either header reply arrives: dispatchRequests' per-peer (not per-any-
    // outstanding) check lets a second, redundant header request go to whichever peer wasn't picked first — this
    // is what puts two header requests in flight at once.
    downloader ! ChainDownloader.BoostConcurrency(2)

    val headerSends =
      (1 to 2).map(_ => networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds))
    headerSends.foreach(_.message.underlyingMsg match
      case ETHPackets.GetBlockHeaders(_, Left(n), _, 0, false) if n == BigInt(1) => ()
      case other => fail(s"expected GetBlockHeaders(1,...), got $other")
    )
    val leakedPeerId = headerSends.head.peerId // never gets a reply until "late", after Done
    val deliveredSend = headerSends(1) // delivered normally, crosses the completion line
    val deliveredPeerId = deliveredSend.peerId
    val deliveredReqId = deliveredSend.message.underlyingMsg match
      case ETHPackets.GetBlockHeaders(reqId, _, _, _, _) => reqId
      case other                                         => fail(s"expected GetBlockHeaders, got $other")

    // Each PeerRequestHandler spawn (one per SendMessageCmd) subscribes twice — a MessageClassifier for its own
    // reply code, and its own PeerDisconnectedClassifier to notice a mid-request disconnect — so two SIMULTANEOUS
    // header requests (dispatched before either reply arrives) produce four subs together here, but every LATER,
    // single request (body, receipts, the revived header, ...) needs its own fresh two collected right before use;
    // reusing a stale list silently searches the wrong batch and fails with "no MessageClassifier(code) among:
    // [some earlier round's subs]".
    val headerSubs = collectSubscribes(peerEventBus, count = 4)
    def adapterIn(subs: Seq[SubscribeCmd], pid: PeerId, code: Int): TypedActorRef[PeerEvent] = subs
      .collectFirst {
        case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(p)), ref) if codes.contains(code) && p == pid =>
          ref
      }
      .getOrElse(fail(s"no MessageClassifier($code) SubscribeCmd for $pid among: $subs"))
    def messageAdapterFor(pid: PeerId, code: Int): TypedActorRef[PeerEvent] = adapterIn(headerSubs, pid, code)
    def nextAdapterFor(pid: PeerId, code: Int): TypedActorRef[PeerEvent] =
      adapterIn(collectSubscribes(peerEventBus, count = 2), pid, code)

    // The "delivered" peer's header1 reply is the ONLY one processed while still in downloading() — it advances
    // bestHeaderNumber to target and drives the rest of this round (body + receipts) to completion. The "leaked"
    // peer's own header request is left unanswered for the rest of the test so far.
    messageAdapterFor(deliveredPeerId, Codes.BlockHeadersCode) ! PeerEvent.MessageFromPeer(
      ETHPackets.BlockHeaders(deliveredReqId, Seq(header1)),
      deliveredPeerId
    )

    // Body + receipts for header1, both served by the same "delivered" peer — the "leaked" peer stays excluded
    // from dispatch throughout (still "in flight" per headerRequestPeers), exactly the bug under test.
    val bodySend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    bodySend.peerId shouldBe deliveredPeerId
    val bodyReqId = bodySend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(reqId, hashes) =>
        hashes shouldBe Seq(header1.hash.value)
        reqId
      case other => fail(s"expected GetBlockBodies, got $other")
    nextAdapterFor(deliveredPeerId, Codes.BlockBodiesCode) ! PeerEvent.MessageFromPeer(
      ETHPackets.BlockBodies(bodyReqId, Seq(emptyBody)),
      deliveredPeerId
    )

    val receiptSend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    receiptSend.peerId shouldBe deliveredPeerId
    val receiptReqId = receiptSend.message.underlyingMsg match
      case ETHPackets.GetReceipts(reqId, hashes) =>
        hashes shouldBe Seq(header1.hash.value)
        reqId
      case other => fail(s"expected GetReceipts, got $other")
    nextAdapterFor(deliveredPeerId, Codes.ReceiptsCode) ! PeerEvent.MessageFromPeer(
      ETHPackets.Receipts68(receiptReqId, RLPList(RLPList())),
      deliveredPeerId
    )

    // Backfill to target=1 completes — bestHeaderNumber>=target, both queues empty, both body/receipt in-flight
    // maps empty — even though the "leaked" peer's header request has never been answered.
    replyToProbe.expectMsg(5.seconds, ChainDownloader.Done)

    // Deliver the "leaked" peer's reply NOW, while the actor is idle(). Content doesn't matter much (bestHeaderNumber
    // has already moved past what this reply could usefully cover, so handleHeaders recognizes it as stale either
    // way) — what matters is whether headerRequestPeers gets cleared. Reusing header1 keeps this a non-empty reply
    // (so it exercises handleHeaders' own staleness check, not the separate empty-headers/emptyHeaderPeers path).
    messageAdapterFor(leakedPeerId, Codes.BlockHeadersCode) ! PeerEvent.MessageFromPeer(
      ETHPackets.BlockHeaders(ETHPackets.nextRequestId, Seq(header1)),
      leakedPeerId
    )

    // Remove the "delivered" peer so ONLY the "leaked" peer remains for the next round — isolating whether the
    // leaked peer can be used again, rather than the backfill merely working around it.
    disconnectAdapterFor(deliveredPeerId) ! PeerEvent.PeerDisconnected(deliveredPeerId)

    downloader ! ChainDownloader.UpdateTarget(BigInt(2))
    downloader ! ChainDownloader.BoostConcurrency(2)

    // Old code: headerRequestPeers still holds the leaked peer, so it's excluded from `available`; with the other
    // peer gone, available is empty and dispatchRequests() sends nothing — this times out.
    // Fixed code: headerRequestPeers was cleared on Done (and/or by the late reply above), so the leaked peer is
    // usable again and this is header2's request.
    val revivedSend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    revivedSend.peerId shouldBe leakedPeerId
    val revivedReqId = revivedSend.message.underlyingMsg match
      case ETHPackets.GetBlockHeaders(reqId, Left(n), _, 0, false) if n == BigInt(2) => reqId
      case other => fail(s"expected the revived peer to be dispatched GetBlockHeaders(2,...), got $other")

    // Same "fresh subs per request" rule as nextAdapterFor above.
    def revivedAdapterFor(code: Int): TypedActorRef[PeerEvent] = adapterIn(
      collectSubscribes(peerEventBus, count = 2),
      leakedPeerId,
      code
    )

    revivedAdapterFor(Codes.BlockHeadersCode) ! PeerEvent.MessageFromPeer(
      ETHPackets.BlockHeaders(revivedReqId, Seq(header2)),
      leakedPeerId
    )

    val revivedBodySend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val revivedBodyReqId = revivedBodySend.message.underlyingMsg match
      case ETHPackets.GetBlockBodies(reqId, hashes) =>
        hashes shouldBe Seq(header2.hash.value)
        reqId
      case other => fail(s"expected GetBlockBodies for header2, got $other")
    revivedAdapterFor(Codes.BlockBodiesCode) ! PeerEvent.MessageFromPeer(
      ETHPackets.BlockBodies(revivedBodyReqId, Seq(emptyBody)),
      leakedPeerId
    )

    val revivedReceiptSend = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    val revivedReceiptReqId = revivedReceiptSend.message.underlyingMsg match
      case ETHPackets.GetReceipts(reqId, hashes) =>
        hashes shouldBe Seq(header2.hash.value)
        reqId
      case other => fail(s"expected GetReceipts for header2, got $other")
    revivedAdapterFor(Codes.ReceiptsCode) ! PeerEvent.MessageFromPeer(
      ETHPackets.Receipts68(revivedReceiptReqId, RLPList(RLPList())),
      leakedPeerId
    )

    replyToProbe.expectMsg(5.seconds, ChainDownloader.Done)

    testKit.stop(downloader)
  }

  // ── Defect 9 (forge's ETC review of 43d1c3eee): findBestStoredHeader's binary search (and the cursor fast-skip
  // ahead of it) both treat "a header exists at number N" as evidence that 1..N are all present too. That breaks
  // for an isolated header: PivotHeaderBootstrap stores a SNAP pivot header directly, with no cursor update and
  // nothing underneath it yet. The rebuild walk that follows (which ALSO seeds bodiesQueue/receiptsQueue) used to
  // silently skip a missing header (`case None => // shouldn't happen`) and keep going, so `best` — and therefore
  // bestHeaderNumber — could overstate what's actually contiguous, permanently hiding the gap from
  // dispatchRequests' header-priority loop (which only ever asks starting at bestHeaderNumber+1).
  it should "clamp bestHeaderNumber at a gap instead of trusting an isolated header above it" taggedAs UnitTest in {
    val storage = new EphemBlockchainTestSetup {}
    val appStateStorage = storage.storagesInstance.storages.appStateStorage
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    // Blocks 1-5 are a genuine contiguous prefix. Block 100 is an isolated header — same shape as a
    // PivotHeaderBootstrap-stored pivot: present on disk, but with nothing underneath it (blocks 6-99 have no
    // header at all) and no cursor update accompanying it. headerMatching/parent-hash chaining is irrelevant here
    // — findBestStoredHeader only ever checks existence (getBlockHeaderByNumber(n).isDefined), never validates a
    // chain, so plain generated headers are enough.
    val chain = BlockHelpers.generateChain(5, BlockHelpers.genesis)
    val pivotHeader: BlockHeader = chain(4).header.copy(number = chain(4).header.number + 95) // block 100

    storage.blockchainWriter
      .storeBlockHeader(chain(0).header)
      .and(storage.blockchainWriter.storeBlockHeader(chain(1).header))
      .and(storage.blockchainWriter.storeBlockHeader(chain(2).header))
      .and(storage.blockchainWriter.storeBlockHeader(chain(3).header))
      .and(storage.blockchainWriter.storeBlockHeader(chain(4).header))
      .and(storage.blockchainWriter.storeBlockHeader(pivotHeader))
      .commit()
    // Directly trusting the cursor at the isolated pivot's number is the fast-skip path's own version of the same
    // assumption break (the class-level comment above getBackfillBestHeader's doc: "a header existing at a high
    // number [does not] imply contiguity below it") — it reaches the exact same rebuild-walk code the binary
    // search's own (arithmetic-dependent, harder to force deterministically) mis-probe would.
    appStateStorage.putBackfillBestHeader(BigInt(100)).commit()

    val peerId = PeerId("gap-peer")
    val peer =
      Peer(peerId, new InetSocketAddress("127.0.0.1", 0), TestProbe(peerId.value).ref, incomingConnection = false)
    val peerStatus = RemoteStatus(
      Capability.ETH68,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    val peerInfo = PeerInfo(
      peerStatus,
      forkAccepted = true,
      chainWeight = peerStatus.chainWeight,
      maxBlockNumber = BigInt(100),
      bestBlockHash = peerStatus.bestHash
    )

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = storage.blockchainReader,
          blockchainWriter = storage.blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = defaultSyncConfig,
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4
        ),
        s"chain-downloader-header-gap-${System.nanoTime()}"
      )

    val handshakeReq = networkPeerManager.expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
    handshakeReq.replyTo ! NetworkPeerManagerActor.HandshakedPeers(Map(peer -> peerInfo))
    peerEventBus.expectMsgType[SubscribeCmd](5.seconds)

    downloader ! ChainDownloader.Start(BigInt(100))
    downloader ! ChainDownloader.BoostConcurrency(4)

    // Old code: findBestStoredHeader trusts the cursor at 100 (the isolated pivot), the rebuild walk silently
    // skips the missing headers 6-99, and bestHeaderNumber ends up 100 == target — no GetBlockHeaders is ever
    // dispatched (bestHeaderNumber < targetBlock is false), and blocks 1-5 and 100 go straight to body/receipt
    // requests instead, permanently hiding the gap.
    // Fixed code: the rebuild walk finds block 6 missing, clamps bestHeaderNumber to 5, and the gap is requested.
    val send = networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds)
    send.message.underlyingMsg match
      case ETHPackets.GetBlockHeaders(_, Left(n), _, 0, false) => n shouldBe BigInt(6)
      case other => fail(s"expected GetBlockHeaders(6,...) to fetch the gap, got $other")

    testKit.stop(downloader)
  }

  /** Collects the next `count` `SubscribeCmd`s seen on `probe`, skipping over anything else interleaved (e.g. an
    * `UnsubscribeAllCmd` from a just-finished PeerRequestHandler unsubscribing before a new one subscribes). Bounded so
    * a genuine wedge fails loudly instead of hanging.
    */
  private def collectSubscribes(probe: TestProbe, count: Int, maxAttempts: Int = 10): Seq[SubscribeCmd] =
    val collected = scala.collection.mutable.Buffer.empty[SubscribeCmd]
    var attempts = 0
    while collected.size < count && attempts < maxAttempts do
      attempts += 1
      probe.receiveOne(5.seconds) match
        case s: SubscribeCmd => collected += s
        case _               => ()
    collected.toSeq

  /** Sends `GetProgress` and waits for the `Progress` reply — both a synchronisation barrier (the actor has drained its
    * mailbox up to this point) and a liveness probe (a reply means the behavior did not wedge or stop).
    */
  private def expectProgress(
      downloader: TypedActorRef[ChainDownloader.Command]
  ): ChainDownloader.Progress =
    val probe = TestProbe()
    val typedProbe: TypedActorRef[ChainDownloader.Progress] = probe.ref.toTyped[ChainDownloader.Progress]
    downloader ! ChainDownloader.GetProgress(typedProbe)
    probe.expectMsgType[ChainDownloader.Progress](3.seconds)

  /** Spawn a Typed ChainDownloader (converted to a Classic ref for `!`). `findBestStoredHeader` probes block 1; mocking
    * it as missing makes the binary search return 0 immediately, leaving the actor in `downloading` with empty queues —
    * no real blockchain or peer infrastructure required. `peersScanInterval` is 1h in TestSyncConfig, so the periodic
    * peer scan never fires during a test (the immediate startup poll lands harmlessly on a fresh probe).
    */
  private def newDownloader(): (TypedActorRef[ChainDownloader.Command], AppStateStorage, TestProbe) =
    val blockchainReader = mock[BlockchainReader]
    val blockchainWriter = mock[BlockchainWriter]
    val appStateStorage = new AppStateStorage(EphemDataSource())
    val networkPeerManager = TestProbe()
    val peerEventBus = TestProbe()
    val replyToProbe = TestProbe()

    blockchainReader.getBlockHeaderByNumber
      .expects(BigInt(1))
      .returning(None)
      .anyNumberOfTimes()
    // The tip the download would extend (block 0 here): looked up when it starts.
    blockchainReader.getBlockHeaderByNumber
      .expects(BigInt(0))
      .returning(None)
      .anyNumberOfTimes()

    val downloader: TypedActorRef[ChainDownloader.Command] = testKit
      .spawn(
        ChainDownloader(
          headerChainCheck = HeaderChainCheck.LinkOnly,
          blockchainReader = blockchainReader,
          blockchainWriter = blockchainWriter,
          appStateStorage = appStateStorage,
          networkPeerManager = networkPeerManager.ref,
          peerEventBus = peerEventBus.ref,
          syncConfig = defaultSyncConfig,
          replyTo = replyToProbe.ref,
          maxConcurrentRequests = 4
        ),
        s"chain-downloader-${System.nanoTime()}"
      )

    (downloader, appStateStorage, networkPeerManager)
