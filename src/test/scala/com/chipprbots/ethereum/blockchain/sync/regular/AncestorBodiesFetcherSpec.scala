package com.chipprbots.ethereum.blockchain.sync.regular

import java.net.InetSocketAddress
import java.util.UUID

import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef

import scala.concurrent.duration.*

import org.scalatest.freespec.AnyFreeSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.BlockHelpers
import com.chipprbots.ethereum.Fixtures.Blocks as FixtureBlocks
import com.chipprbots.ethereum.blockchain.sync.PeersClient
import com.chipprbots.ethereum.blockchain.sync.TestSyncConfig
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.network.Peer
import com.chipprbots.ethereum.network.PeerActor
import com.chipprbots.ethereum.network.PeerId
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.testing.Tags.*

/** B-552 (spec 018 C9a, forge W7): the fetch of the bodies of ancestor blocks asks a peer that may hold the lowest
  * block wanted, and a peer that answers with none of them is passed over for the rest of the fetch, not blacklisted:
  * it may have pruned the history, as a go-ethereum node run with `--history.chain=postmerge` has.
  */
class AncestorBodiesFetcherSpec extends ScalaTestWithActorTestKit with AnyFreeSpecLike with Matchers:

  "AncestorBodiesFetcher" - {
    "should ask a peer that may hold the lowest block wanted (B-552)" taggedAs (UnitTest, SyncTest) in new Setup:
      nextRequest().peerSelector shouldBe PeersClient.BestPeerHoldingBlock(lowest, Set.empty)

    "should pass over a peer that answered with no body, not blacklist it, and ask another (B-552)" taggedAs (
      UnitTest,
      SyncTest
    ) in new Setup:
      nextRequest().replyTo ! PeersClient.Response(peerA, ETHPackets.BlockBodies(BigInt(1), Nil))
      // the next message of the peers client is the next request: a blacklisting would have come first, and failed this
      nextRequest().peerSelector shouldBe PeersClient.BestPeerHoldingBlock(lowest, Set(peerA.id))
  }

  trait Setup extends TestSyncConfig:
    val peersClient: TestProbe[PeersClient.Command] = createTestProbe[PeersClient.Command]()
    val parent: TestProbe[BlockFetcher.FetchCommand] = createTestProbe[BlockFetcher.FetchCommand]()
    val peerProbe: TestProbe[PeerActor.Command] = createTestProbe[PeerActor.Command]()
    val peerA: Peer =
      Peer(PeerId("a"), new InetSocketAddress("127.0.0.1", 0), peerProbe.ref, incomingConnection = false)

    val chain: Seq[Block] = BlockHelpers.generateChain(3, FixtureBlocks.Genesis.block)
    val lowest: BigInt = chain.map(_.number.value).min

    // the first request is sent as the fetcher starts
    val fetcher: ActorRef[AncestorBodiesFetcher.Command] = spawn(
      AncestorBodiesFetcher(peersClient.ref, defaultSyncConfig, chain.map(_.header), parent.ref),
      s"ancestor-bodies-fetcher-${UUID.randomUUID()}"
    )

    def nextRequest(): PeersClient.Request[?] = peersClient.expectMessageType[PeersClient.Request[?]](5.seconds)
