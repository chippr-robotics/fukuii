package com.chipprbots.ethereum.blockchain.sync.regular

import java.net.InetSocketAddress
import java.util.UUID

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import org.scalatest.freespec.AnyFreeSpecLike
import org.scalatest.matchers.should.Matchers
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.Fixtures.Blocks as FixtureBlocks
import com.chipprbots.ethereum.blockchain.sync.Blacklist.BlacklistReason
import com.chipprbots.ethereum.blockchain.sync.PeerListSupportNg.PeerWithInfo
import com.chipprbots.ethereum.blockchain.sync.PeersClient
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.PeerInfo
import com.chipprbots.ethereum.network.NetworkPeerManagerActor.RemoteStatus
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.Capability
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config

/** B-856: the headers fetcher asked the peer of highest chain weight every time. One that answered empty, sitting on
  * the block before the one asked for, was asked again every retry interval for 20 minutes and more, while the peer
  * that announced the block was never asked. The peers client is a probe here; the peer it would choose is worked out
  * with its own selection code, on a pool of three peers, so each test sees which peer each request reaches.
  */
class HeadersFetcherSpec extends ScalaTestWithActorTestKit with AnyFreeSpecLike with Matchers:

  "HeadersFetcher" - {
    "should ask another peer for a block the best peer answers empty, and fetch it there (B-856)" taggedAs (
      UnitTest,
      SyncTest
    ) in new Setup:
      // A, of the highest chain weight, lacks block N and answers empty; B holds it
      holders = Set(peerB.id)
      fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN, amount)
      serveNext() shouldBe Some(peerA)
      supervisor.expectMessage(5.seconds, BlockFetcher.RetryHeadersRequest)

      // BlockFetcher asks for the same block again: A is left out, and B is asked
      fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN, amount)
      serveNext() shouldBe Some(peerB)
      lastSelector shouldBe PeersClient.BestPeerHoldingBlock(blockN, Set(peerA.id))
      val received: BlockFetcher.ReceivedHeaders = supervisor.expectMessageType[BlockFetcher.ReceivedHeaders](5.seconds)
      received.peer shouldBe peerB
      received.headers.map(_.number.value) shouldBe Seq(blockN)

    "should ask every peer again, after the retry interval, once each answered empty (B-856)" taggedAs (
      UnitTest,
      SyncTest
    ) in new Setup:
      // no peer holds block N yet: each is asked once, in order of chain weight
      holders = Set.empty
      Seq(peerA, peerB, peerC).foreach { expected =>
        fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN, amount)
        serveNext() shouldBe Some(expected)
        supervisor.expectMessage(5.seconds, BlockFetcher.RetryHeadersRequest)
      }

      // all passed over: no peer is left to ask, and the request is retried after the interval
      fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN, amount)
      serveNext() shouldBe None
      lastSelector shouldBe PeersClient.BestPeerHoldingBlock(blockN, Set(peerA.id, peerB.id, peerC.id))
      supervisor.expectMessage(5.seconds, BlockFetcher.RetryHeadersRequest)

      // then they are all asked again, from the best
      fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN, amount)
      serveNext() shouldBe Some(peerA)
      lastSelector shouldBe PeersClient.BestPeerHoldingBlock(blockN, Set.empty)

    "should pass over a peer whose request failed (B-856)" taggedAs (UnitTest, SyncTest) in new Setup:
      fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN, amount)
      val request: PeersClient.Request[?] = peersClient.expectMessageType[PeersClient.Request[?]](5.seconds)
      // a maintained (static or trusted) peer is not blacklisted: only the fetcher's own set keeps it from being asked
      request.replyTo ! PeersClient.RequestFailed(peerA, BlacklistReason.RegularSyncRequestFailed("timeout"))
      // blacklisted as before, which the peers client may refuse for a maintained peer
      peersClient.expectMessageType[PeersClient.BlacklistPeer](5.seconds).peerId shouldBe peerA.id
      supervisor.expectMessage(5.seconds, BlockFetcher.RetryHeadersRequest)

      // and left out of the next request for the block
      fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN, amount)
      peersClient.expectMessageType[PeersClient.Request[?]](5.seconds).peerSelector shouldBe
        PeersClient.BestPeerHoldingBlock(blockN, Set(peerA.id))

    "should forget the peers passed over once headers arrive, or another block is asked for (B-856)" taggedAs (
      UnitTest,
      SyncTest
    ) in new Setup:
      holders = Set(peerB.id)
      fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN, amount)
      serveNext() shouldBe Some(peerA)
      supervisor.expectMessage(5.seconds, BlockFetcher.RetryHeadersRequest)

      // another block: A is asked for it again
      fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN + 1, amount)
      serveNext() shouldBe Some(peerA)
      lastSelector shouldBe PeersClient.BestPeerHoldingBlock(blockN + 1, Set.empty)
      supervisor.expectMessage(5.seconds, BlockFetcher.RetryHeadersRequest)

      // back to N: A answered empty for N + 1 only, so it is asked for N again, then B serves it
      fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN, amount)
      serveNext() shouldBe Some(peerA)
      lastSelector shouldBe PeersClient.BestPeerHoldingBlock(blockN, Set.empty)
      supervisor.expectMessage(5.seconds, BlockFetcher.RetryHeadersRequest)
      fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN, amount)
      serveNext() shouldBe Some(peerB)
      supervisor.expectMessageType[BlockFetcher.ReceivedHeaders](5.seconds).peer shouldBe peerB

      // headers arrived: nobody is passed over for N any longer
      fetcher ! HeadersFetcher.FetchHeadersByNumber(blockN, amount)
      serveNext() shouldBe Some(peerA)
      lastSelector shouldBe PeersClient.BestPeerHoldingBlock(blockN, Set.empty)

    "should ask by hash of the best peer, or of the best one not passed over (B-856)" taggedAs (
      UnitTest,
      SyncTest
    ) in {
      val hash = ByteString("some-hash")
      HeadersFetcher.selector(Right(hash), Set.empty) shouldBe PeersClient.BestPeer
      HeadersFetcher.selector(Right(hash), Set(PeerId("a"))) shouldBe PeersClient.ExcludingPeers(Set(PeerId("a")))
      HeadersFetcher.selector(Left(BigInt(7)), Set(PeerId("a"))) shouldBe
        PeersClient.BestPeerHoldingBlock(BigInt(7), Set(PeerId("a")))
    }
  }

  class Setup extends TestSyncConfig:
    override lazy val syncConfig: Config.SyncConfig = defaultSyncConfig.copy(syncRetryInterval = 50.millis)

    val peersClient: TestProbe[PeersClient.Command] = createTestProbe[PeersClient.Command]()
    val supervisor: TestProbe[BlockFetcher.FetchCommand] = createTestProbe[BlockFetcher.FetchCommand]()
    val fetcher: ActorRef[HeadersFetcher.HeadersFetcherCommand] =
      spawn(HeadersFetcher(peersClient.ref, syncConfig, supervisor.ref), s"headers-fetcher-${UUID.randomUUID()}")

    val amount: BigInt = BigInt(10)
    val headerN: BlockHeader = BlockHelpers.generateChain(3, FixtureBlocks.Genesis.block).last.header
    val blockN: BigInt = headerN.number.value

    private def peer(name: String, port: Int): Peer =
      Peer(
        PeerId(name),
        new InetSocketAddress("127.0.0.1", port),
        createTestProbe[PeerActor.Command]().ref,
        incomingConnection = false
      )
    val peerA: Peer = peer("A", 1)
    val peerB: Peer = peer("B", 2)
    val peerC: Peer = peer("C", 3)

    private def info(weight: Int): PeerInfo =
      val status = RemoteStatus(
        Capability.ETH68,
        1,
        ChainWeight.totalDifficultyOnly(BigInt(weight)),
        ByteString("best-hash"),
        ByteString("genesis-hash")
      )
      PeerInfo(
        status,
        status.chainWeight,
        forkAccepted = true,
        maxBlockNumber = blockN,
        bestBlockHash = status.bestHash
      )

    // three eth/68 peers, A the best by chain weight, then B, then C
    val pool: Map[PeerId, PeerWithInfo] = Map(
      peerA.id -> PeerWithInfo(peerA, info(300)),
      peerB.id -> PeerWithInfo(peerB, info(200)),
      peerC.id -> PeerWithInfo(peerC, info(100))
    )

    // the peers that answer block N with its header; the others answer empty
    var holders: Set[PeerId] = Set.empty
    var lastSelector: PeersClient.PeerSelector = PeersClient.BestPeer

    private val log: Logger = LoggerFactory.getLogger(classOf[HeadersFetcherSpec])

    /** The peer the peers client would choose, by its own code: the best by chain weight of those the selector allows.
      */
    def choose(selector: PeersClient.PeerSelector): Option[Peer] = selector match
      case PeersClient.BestPeerHoldingBlock(block, exclude) =>
        PeersClient.bestPeer(PeersClient.peersHoldingBlock(pool, block, exclude), log)
      case other => fail(s"headers by number asked with selector $other")

    /** Answers the next request as the peers client and the chosen peer would. Returns the peer, None when none was. */
    def serveNext(): Option[Peer] =
      val request = peersClient.expectMessageType[PeersClient.Request[?]](5.seconds)
      lastSelector = request.peerSelector
      val requestId = request.message match
        case msg: ETHPackets.GetBlockHeaders => msg.requestId
        case other                           => fail(s"unexpected request $other")
      val chosen = choose(request.peerSelector)
      val reply: PeersClient.ResponseMessage = chosen match
        case None => PeersClient.NoSuitablePeer
        case Some(p) =>
          val headers = if holders.contains(p.id) then Seq(headerN) else Nil
          PeersClient.Response(p, ETHPackets.BlockHeaders(requestId, headers))
      request.replyTo ! reply
      chosen
