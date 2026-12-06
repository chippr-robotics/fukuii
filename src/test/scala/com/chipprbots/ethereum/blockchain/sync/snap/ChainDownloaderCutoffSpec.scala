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
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistReason.BlockHeaderValidationFailed
import com.chipprbots.ethereum.blockchain.sync.CacheBasedBlacklist
import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.consensus.validators.std.MptListValidator
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.ArchiveNodeStorage
import com.chipprbots.ethereum.db.storage.NodeStorage
import com.chipprbots.ethereum.db.storage.SerializingMptStorage
import com.chipprbots.ethereum.db.storage.history.HistoryCutoff
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie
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

/** Spec 018 T296 and the downloader half of T330 (C9a PR3, decision 4; F-B1, F-B3, V-B6): the backfill with a history
  * cutoff C.
  *
  *   - no body or receipt below C is queued or asked for; the cursors read and start at C - 1;
  *   - the header download still runs from genesis, every header stored with its exact chain weight, and a header chain
  *     whose header at C (at the anchor, for `pivot`) has another hash is refused;
  *   - with `pivot` (cutoff P + 1 anchored on P, target P) no body or receipt is asked for at all, the headers are;
  *   - a body or receipts answered below the floor after the cutoff was recorded (the intent) are dropped at the store,
  *     except a body asked for ahead of the rest (the ancestor window) and the pivot's body;
  *   - with none, the requests are today's.
  *
  * One eth/68 peer (no advertised range), three hashes to a request. Blocks with empty bodies, so each body and receipt
  * list delivered matches its header.
  */
class ChainDownloaderCutoffSpec
    extends ScalaTestWithActorTestKit()
    with AnyFlatSpecLike
    with Matchers
    with Eventually
    with TestSyncConfig:

  implicit private val classicSystem: org.apache.pekko.actor.ActorSystem = system.classicSystem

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

  private val PeerName = "p68"

  /** Each block's body is empty and its header commits to that (and to no receipts). */
  private def emptyBodied(b: Block): Block =
    Block(
      b.header.copy(
        transactionsRoot = TrieRoot(BlockHeader.EmptyMpt),
        ommersHash = BlockHash(BlockHeader.EmptyOmmers),
        receiptsRoot = TrieRoot(BlockHeader.EmptyMpt)
      ),
      BlockBody.empty
    )

  /** Each block's body is one transfer, and its header commits to that (and to no ommers). */
  private def oneTransfer(b: Block): Block =
    val tx = SignedTransaction.sign(
      LegacyTransaction(
        nonce = b.header.number.value,
        gasPrice = GasPrice(1),
        gasLimit = GasAmount(21000),
        receivingAddress = Some(Address(1)),
        value = 1,
        payload = ByteString.empty
      ),
      BlockHelpers.keyPair,
      None
    )
    val storage = new SerializingMptStorage(new ArchiveNodeStorage(new NodeStorage(EphemDataSource())))
    val root = MerklePatriciaTrie[Int, SignedTransaction](storage)(using
      MptListValidator.intByteArraySerializable,
      SignedTransaction.byteArraySerializable
    ).put(0, tx).getRootHash
    Block(
      b.header.copy(
        transactionsRoot = TrieRoot(ByteString(root)),
        ommersHash = BlockHash(BlockHeader.EmptyOmmers),
        receiptsRoot = TrieRoot(BlockHeader.EmptyMpt)
      ),
      BlockBody(List(tx), Nil)
    )

  final private case class Sent(requestId: BigInt, hashes: Seq[ByteString], kind: String, from: BigInt = 0)

  /** A downloader over the genesis and, with `headersStored`, the headers of blocks 1..`length` (no body, no receipt).
    */
  final private class Harness(
      layout: Boolean,
      length: Int,
      headersStored: Boolean,
      cutoff: Option[Harness => HistoryCutoff] = None,
      withTransactions: Boolean = false
  ):
    val blacklist = new RecordingBlacklist
    val storage: EphemOnLayout = new EphemOnLayout:
      def pathLive: Boolean = layout
    val genesis: Block = emptyBodied(BlockHelpers.genesis)
    val chain: Vector[Block] =
      genesis +: BlockHelpers
        .generateChain(length, genesis, if withTransactions then oneTransfer else emptyBodied)
        .toVector
    def hashOf(n: Int): ByteString = chain(n).hash.value
    def hashesOf(ns: Range): Seq[ByteString] = ns.map(hashOf)

    val appState = storage.storagesInstance.storages.appStateStorage
    private val writer = storage.blockchainWriter
    val genesisWeight: ChainWeight = ChainWeight.totalDifficultyOnly(genesis.header.difficulty.value)
    writer.storeBlockHeader(genesis.header).and(writer.storeChainWeight(genesis.header.hash, genesisWeight)).commit()
    writer.storeBlockBody(genesis.header.hash, genesis.body).commit()
    if headersStored then
      chain.tail.foreach(b => writer.storeBlockHeader(b.header).commit())
      appState.putBackfillBestHeader(BigInt(length)).commit()
    cutoff.foreach(c => appState.recordHistoryCutoff(c(this)).commit())

    val networkPeerManager: TestProbe = TestProbe()
    val peerEventBus: TestProbe = TestProbe()
    val replyTo: TestProbe = TestProbe()

    private val status = RemoteStatus(
      Capability.ETH68,
      1,
      ChainWeight.totalDifficultyOnly(1),
      ByteString("best-hash"),
      ByteString("genesis-hash")
    )
    private val peer =
      Peer(PeerId(PeerName), new InetSocketAddress("127.0.0.1", 0), TestProbe(PeerName).ref, incomingConnection = false)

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
          blockHeadersPerRequest = 64,
          blacklistDuration = 10.minutes
        ),
        replyTo = replyTo.ref.toTyped[ChainDownloader.Done.type],
        maxConcurrentRequests = 1,
        blacklist = blacklist
      ),
      s"chain-downloader-cutoff-${System.nanoTime()}"
    )

    networkPeerManager
      .expectMsgType[NetworkPeerManagerActor.GetHandshakedPeersCmd](5.seconds)
      .replyTo ! NetworkPeerManagerActor
      .HandshakedPeers(Map(peer -> PeerInfo(status, status.chainWeight, true, BigInt(1000), status.bestHash)))
    peerEventBus.expectMsgType[SubscribeCmd](5.seconds) // the disconnect subscription: the peer is known
    networkPeerManager.ignoreMsg { case _: NetworkPeerManagerActor.GetHandshakedPeersCmd => true }

    def start(target: Int = length): Unit =
      downloader ! ChainDownloader.Start(BigInt(target))
      downloader ! ChainDownloader.BoostConcurrency(1)

    def progress(): ChainDownloader.Progress =
      val probe = TestProbe()
      downloader ! ChainDownloader.GetProgress(probe.ref.toTyped[ChainDownloader.Progress])
      probe.expectMsgType[ChainDownloader.Progress](3.seconds)

    def nextRequest(): Sent =
      networkPeerManager.expectMsgType[NetworkPeerManagerActor.SendMessageCmd](5.seconds).message.underlyingMsg match
        case ETHPackets.GetBlockBodies(id, hashes)               => Sent(id, hashes, "bodies")
        case ETHPackets.GetReceipts(id, hashes)                  => Sent(id, hashes, "receipts")
        case ETHPackets.GetBlockHeaders(id, Left(from), _, _, _) => Sent(id, Nil, "headers", from)
        case other                                               => fail(s"unexpected request $other")

    def noRequest(): Unit = networkPeerManager.expectNoMessage(300.millis)

    private def replyAddress(code: Int): TypedActorRef[PeerEvent] =
      @annotation.tailrec
      def next(): TypedActorRef[PeerEvent] =
        peerEventBus.expectMsgType[Any](5.seconds) match
          case SubscribeCmd(MessageClassifier(codes, PeerSelector.WithId(id)), ref)
              if id == PeerId(PeerName) && codes.contains(code) =>
            ref
          case _ => next()
      next()

    def answerHeaders(sent: Sent, headers: Seq[BlockHeader]): Unit =
      replyAddress(Codes.BlockHeadersCode) ! PeerEvent.MessageFromPeer(
        ETHPackets.BlockHeaders(sent.requestId, headers),
        PeerId(PeerName)
      )

    def answerBodies(sent: Sent): Unit =
      val bodies = sent.hashes.map(h => chain.find(_.hash.value == h).getOrElse(fail("unknown hash")).body)
      replyAddress(Codes.BlockBodiesCode) ! PeerEvent.MessageFromPeer(
        ETHPackets.BlockBodies(sent.requestId, bodies),
        PeerId(PeerName)
      )

    def bodyStored(n: Int): Boolean = storage.blockchainReader.getBlockBodyByHash(chain(n).header.hash).isDefined

    def stop(): Unit = testKit.stop(downloader)

  private def atBlock(n: Int)(h: Harness): HistoryCutoff = HistoryCutoff(n, h.hashOf(n))

  // ── what is asked for ────────────────────────────────────────────────────────────────────────────────────────────

  for pathLive <- EphemOnLayout.Both do
    "ChainDownloader with a history cutoff" should s"ask for no body and no receipt below it, its cursors at C - 1 ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h = new Harness(pathLive, 12, headersStored = true, cutoff = Some(atBlock(6)))
      h.appState.getBackfillBestBody() shouldBe BigInt(5)
      h.appState.getBackfillBestReceipt() shouldBe BigInt(5)
      h.start()
      val first = h.nextRequest()
      first.kind shouldBe "bodies"
      first.hashes shouldBe h.hashesOf(6 to 8)
      val p = h.progress()
      p.bodiesQueued shouldBe 4 // 9..12
      p.receiptsQueued shouldBe 7 // 6..12
      h.stop()
    }

    it should s"ask for every body and receipt from block 1 with none (today's requests) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h = new Harness(pathLive, 12, headersStored = true)
      h.start()
      h.nextRequest().hashes shouldBe h.hashesOf(1 to 3)
      val p = h.progress()
      p.bodiesQueued shouldBe 9
      p.receiptsQueued shouldBe 12
      h.stop()
    }

    it should s"start at the floor on a datadir whose cursors were written before the cutoff (pre-C9a, a reset to 0) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h = new Harness(pathLive, 12, headersStored = true, cutoff = Some(atBlock(6)))
      // values written as a reset leaves them, under the floor; read through it
      h.appState.put(com.chipprbots.ethereum.db.storage.AppStateStorage.Keys.BackfillBestBody, "0").commit()
      h.appState.put(com.chipprbots.ethereum.db.storage.AppStateStorage.Keys.BackfillBestReceipt, "0").commit()
      h.start()
      h.nextRequest().hashes shouldBe h.hashesOf(6 to 8)
      h.progress().receiptsQueued shouldBe 7
      h.stop()
    }

    it should s"download the headers from genesis, with the exact chain weight, and queue bodies only from the cutoff ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h = new Harness(pathLive, 12, headersStored = false, cutoff = Some(atBlock(6)))
      h.start()
      val ask = h.nextRequest()
      ask.kind shouldBe "headers"
      ask.from shouldBe BigInt(1)
      h.answerHeaders(ask, h.chain.tail.map(_.header))
      eventually(h.appState.getBackfillBestHeader() shouldBe BigInt(12))
      val expected = h.chain.tail.foldLeft(h.genesisWeight)((w, b) => w.increase(b.header))
      h.storage.blockchainReader.getChainWeightByHash(h.chain(12).header.hash) shouldBe Some(expected)
      (1 to 12).foreach(n =>
        h.storage.blockchainReader.getBlockHeaderByNumber(n).map(_.hash) shouldBe Some(h.chain(n).hash)
      )
      val bodies = h.nextRequest()
      bodies.kind shouldBe "bodies"
      bodies.hashes shouldBe h.hashesOf(6 to 8)
      h.stop()
    }

    it should s"refuse a header chain whose header at the cutoff has another hash, and blacklist the peer ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h = new Harness(
        pathLive,
        12,
        headersStored = false,
        cutoff = Some(_ => HistoryCutoff(6, ByteString(Array.fill(32)(0x0f.toByte))))
      )
      h.start()
      val ask = h.nextRequest()
      h.answerHeaders(ask, h.chain.tail.map(_.header))
      eventually {
        h.blacklist.addedReasons.map(_._2.reasonType) shouldBe Vector(
          BlockHeaderValidationFailed.reasonType
        )
      }
      // the parent-link check keeps the linked prefix below the cutoff, and nothing from it up
      h.appState.getBackfillBestHeader() shouldBe BigInt(5)
      h.storage.blockchainReader.getBlockHeaderByNumber(6) shouldBe None
      h.stop()
    }

    it should s"with pivot (cutoff P + 1 anchored on P) download every header and no body or receipt, and complete ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h =
        new Harness(
          pathLive,
          12,
          headersStored = false,
          cutoff = Some(hh => HistoryCutoff(13, hh.hashOf(12), anchored = true))
        )
      h.start(target = 12)
      val ask = h.nextRequest()
      ask.kind shouldBe "headers"
      ask.from shouldBe BigInt(1)
      h.answerHeaders(ask, h.chain.tail.map(_.header))
      h.replyTo.expectMsg(5.seconds, ChainDownloader.Done)
      h.noRequest()
      h.appState.getBackfillBestHeader() shouldBe BigInt(12)
      (1 to 12).foreach(n => h.bodyStored(n) shouldBe false)
      h.appState.getHistoryEarliest() shouldBe Some(BigInt(13))
      h.stop()
    }

    // spec 018 T334 (PR4, d1a): a pivot cutoff's anchor is this node's own record of where its last hand-off was, not a
    // point the operator configured. A re-SNAP onto a heavier branch that forks below it downloads that branch's headers
    // through the anchor's height before its hand-off can re-anchor the cutoff: refusing them would blacklist every peer
    // that serves the heavier chain, and the hand-off would wait for the headers for ever.
    it should s"follow, with pivot, a header chain whose block at the anchor has another hash: the hand-off re-anchors it ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h = new Harness(
        pathLive,
        12,
        headersStored = false,
        cutoff = Some(_ => HistoryCutoff(13, ByteString(Array.fill(32)(0x0e.toByte)), anchored = true))
      )
      h.start(target = 12)
      h.answerHeaders(h.nextRequest(), h.chain.tail.map(_.header))
      h.replyTo.expectMsg(5.seconds, ChainDownloader.Done)
      h.blacklist.addedReasons shouldBe empty
      h.appState.getBackfillBestHeader() shouldBe BigInt(12)
      h.stop()
    }

    // ── the transaction-index window (T335, V-W8) ────────────────────────────────────────────────────────────────────

    it should s"store a body below head + 1 - W without its transaction-index rows, and one inside the window with them ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h = new Harness(pathLive, 12, headersStored = true, withTransactions = true)
      h.appState.setTxIndexWindow(4) // the head is 12: blocks 9 to 12 are the window
      h.appState.putBestBlockInfo(com.chipprbots.ethereum.domain.appstate.BlockInfo(h.hashOf(12), 12)).commit()
      h.start()
      (1 to 4).foreach(_ => h.answerBodies(h.nextRequest()))
      eventually((1 to 12).foreach(n => h.bodyStored(n) shouldBe true))
      def row(n: Int): Option[com.chipprbots.ethereum.db.storage.TransactionMappingStorage.TransactionLocation] =
        h.storage.storagesInstance.storages.transactionMappingStorage
          .get(h.chain(n).body.transactionList.head.hash.value)
      (1 to 8).foreach(n => withClue(s"block $n: ")(row(n) shouldBe None))
      (9 to 12).foreach(n => withClue(s"block $n: ")(row(n).map(_.blockHash) shouldBe Some(h.hashOf(n))))
      h.stop()
    }

    it should s"store every body with its rows when no window is set (today's) ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h = new Harness(pathLive, 12, headersStored = true, withTransactions = true)
      h.start()
      (1 to 4).foreach(_ => h.answerBodies(h.nextRequest()))
      eventually((1 to 12).foreach(n => h.bodyStored(n) shouldBe true))
      (1 to 12).foreach(n =>
        h.storage.storagesInstance.storages.transactionMappingStorage
          .get(h.chain(n).body.transactionList.head.hash.value)
          .map(_.blockHash) shouldBe Some(h.hashOf(n))
      )
      h.stop()
    }

    // ── what is stored (T330, V-B6, F-B3) ─────────────────────────────────────────────────────────────────────────────

    it should s"drop at the store a body answered below a cutoff recorded after the request ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h = new Harness(pathLive, 12, headersStored = true)
      h.start()
      val asked = h.nextRequest()
      asked.hashes shouldBe h.hashesOf(1 to 3)
      h.appState.recordHistoryCutoff(atBlock(6)(h)).commit() // the intent, between request and answer
      h.answerBodies(asked)
      val next = h.nextRequest() // the answer was handled: the next batch is asked for
      next.hashes shouldBe h.hashesOf(4 to 6)
      (1 to 3).foreach(n => h.bodyStored(n) shouldBe false)
      h.appState.getBackfillBestBody() shouldBe BigInt(5)
      h.answerBodies(next)
      h.nextRequest()
      h.bodyStored(4) shouldBe false
      h.bodyStored(6) shouldBe true // at the cutoff: kept
      h.stop()
    }

    // spec 018 T334 / T342 (C9a PR4; d5 (a), V-B6): the intent, written in the downloader's own message and answered
    it should s"write a history intent in its own message, answer it, and drop a body answered below it after ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h = new Harness(pathLive, 12, headersStored = true)
      h.start()
      val asked = h.nextRequest()
      asked.hashes shouldBe h.hashesOf(1 to 3)
      val answers = TestProbe()
      val cutoff = atBlock(6)(h)
      h.downloader ! ChainDownloader.RecordHistoryCutoff(
        cutoff,
        answers.ref.toTyped[com.chipprbots.ethereum.db.storage.history.HistoryIntent.Recorded]
      )
      answers.expectMsg(
        5.seconds,
        com.chipprbots.ethereum.db.storage.history.HistoryIntent.Recorded(cutoff, ChainDownloader.IntentWriter, None)
      )
      h.appState.getHistoryCutoff() shouldBe Some(cutoff)
      h.appState.getBackfillBestBody() shouldBe BigInt(5)
      h.answerBodies(asked)
      h.nextRequest().hashes shouldBe h.hashesOf(4 to 6)
      (1 to 3).foreach(n => h.bodyStored(n) shouldBe false)
      h.stop()
    }

    it should s"keep a body asked for ahead of the rest (the ancestor window) and the pivot's body below the floor ${EphemOnLayout.name(pathLive)}" taggedAs UnitTest in {
      val h = new Harness(pathLive, 12, headersStored = true)
      // the window below the pivot (12), asked for ahead of the queue (FetchBodies, as SNAP's finalisation sends it)
      h.downloader ! ChainDownloader.FetchBodies(h.hashesOf(10 to 12))
      h.start()
      val window = h.nextRequest()
      window.hashes shouldBe h.hashesOf(10 to 12)
      // pivot's cutoff P + 1, recorded between the request and the answer
      h.appState.recordHistoryCutoff(HistoryCutoff(13, h.hashOf(12), anchored = true)).commit()
      h.answerBodies(window)
      eventually((10 to 12).foreach(n => h.bodyStored(n) shouldBe true))
      h.stop()
    }
