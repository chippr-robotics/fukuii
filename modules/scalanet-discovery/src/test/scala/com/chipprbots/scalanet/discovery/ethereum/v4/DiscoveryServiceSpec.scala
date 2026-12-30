package com.chipprbots.scalanet.discovery.ethereum.v4

import cats.implicits.*
import cats.effect.Ref
import com.chipprbots.scalanet.discovery.crypto.{PublicKey, SigAlg, Signature}
import com.chipprbots.scalanet.discovery.ethereum.{DiscoveryStats, EthereumNodeRecord, Node, RejectReason}
import com.chipprbots.scalanet.discovery.ethereum.KeyValueTag, KeyValueTag.NetworkId
import com.chipprbots.scalanet.discovery.ethereum.codecs.DefaultCodecs
import com.chipprbots.scalanet.discovery.ethereum.v4.mocks.{AwaitCondition, MockSigAlg}
import com.chipprbots.scalanet.discovery.ethereum.v4.DiscoveryNetwork.Peer
import com.chipprbots.scalanet.discovery.ethereum.v4.KBucketsWithSubnetLimits.SubnetLimits
import com.chipprbots.scalanet.kademlia.Xor
import com.chipprbots.scalanet.NetUtils.aRandomAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import cats.effect.{Deferred, IO}
import cats.effect.testkit.TestControl
import cats.effect.unsafe.implicits.global

import org.scalatest.Assertion
import org.scalatest.flatspec.AsyncFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.Inspectors
import org.scalatest.prop.TableDrivenPropertyChecks
import scala.concurrent.duration.*
import scala.util.Random
import java.net.InetAddress
import scodec.bits.ByteVector

class DiscoveryServiceSpec extends AsyncFlatSpec with Matchers with TableDrivenPropertyChecks:
  import DiscoveryService.{State, BondingResults}
  import DiscoveryServiceSpec.*
  // Bring DefaultCodecs' given instances (Codec[Content], etc.) into scope.
  // Scala 3 wildcard imports do NOT carry given/implicit instances by default.
  import DefaultCodecs.given

  def test(fixture: Fixture) =
    fixture.test.timeout(15.seconds).unsafeToFuture()

  behavior of "isBonded"

  trait IsBondedFixture extends Fixture:
    override val test = for
      _ <- stateRef.update(setupState)
      isBonded <- service.isBonded(peer)
    yield isBonded shouldBe expected

    def setupState: State[InetSocketAddress] => State[InetSocketAddress] = identity
    def peer: Peer[InetSocketAddress]
    def expected: Boolean

  it should "return true for self" in test {
    new IsBondedFixture:
      override def peer = localPeer
      override def expected = true
  }
  it should "return false for unknown nodes" in test {
    new IsBondedFixture:
      override def peer = remotePeer
      override def expected = false
  }
  it should "return true for nodes that responded to pongs within the expiration period" in test {
    new IsBondedFixture:
      override def peer = remotePeer
      override def expected = true
      override def setupState = _.withLastPongTimestamp(remotePeer, System.currentTimeMillis)
  }
  it should "return false for nodes that responded to pongs earlier than the expiration period" in test {
    new IsBondedFixture:
      override def peer = remotePeer
      override def expected = false
      override def setupState =
        _.withLastPongTimestamp(remotePeer, System.currentTimeMillis - config.bondExpiration.toMillis - 1000)
  }
  it should "return true for nodes that are being pinged right now but responded within expiration" in test {
    new IsBondedFixture:
      override def peer = remotePeer
      override def expected = true
      override def setupState =
        _.withBondingResults(remotePeer, BondingResults.unsafe())
          .withLastPongTimestamp(remotePeer, System.currentTimeMillis - config.bondExpiration.toMillis + 1000)
  }
  it should "return false for nodes that are being pinged right now but are otherwise expired" in test {
    new IsBondedFixture:
      override def peer = remotePeer
      override def expected = false
      override def setupState =
        _.withBondingResults(remotePeer, BondingResults.unsafe())
          .withLastPongTimestamp(remotePeer, System.currentTimeMillis - config.bondExpiration.toMillis - 1000)
  }
  it should "return false for nodes that changed their address" in test {
    new IsBondedFixture:
      override def peer = Peer(remotePublicKey, aRandomAddress())
      override def expected = false
      override def setupState =
        _.withLastPongTimestamp(
          Peer(remotePublicKey, remoteAddress),
          System.currentTimeMillis
        )
  }

  behavior of "initBond"

  it should "return a the current ENR sequence if there's no current bonding running" in test {
    new Fixture:
      override val test =
        for maybeExistingResults <- service.initBond(remotePeer)
        yield maybeExistingResults shouldBe empty
  }
  it should "return the existing deferred result if bonding is already running" in test {
    new Fixture:
      override val test = for
        _ <- service.initBond(remotePeer)
        maybeExistingResults <- service.initBond(remotePeer)
      yield maybeExistingResults should not be empty
  }

  behavior of "completePong"

  trait InitBondFixture extends Fixture:
    def responded: Boolean
    override val test = for
      _ <- service.initBond(remotePeer)
      pongReceived <- stateRef.get.map { state =>
        state.bondingResultsMap(remotePeer).pongReceived
      }
      _ <- service.completePong(remotePeer, responded = responded)
      state <- stateRef.get
      bonded <- pongReceived.get
    yield
      bonded shouldBe responded
      state.bondingResultsMap.get(remotePeer) shouldBe empty

  it should "complete the deferred with true if the peer respond" in test {
    new InitBondFixture:
      override def responded = true
  }
  it should "complete the deferred with false if did not respond" in test {
    new InitBondFixture:
      override def responded = false
  }

  behavior of "awaitPing"

  it should "wait up to the request timeout if there's no ping" in test {
    new Fixture:
      override lazy val config = defaultConfig.copy(
        requestTimeout = 200.millis
      )
      override val test = for
        _ <- service.initBond(remotePeer)
        time0 <- service.currentTimeMillis
        _ <- service.awaitPing(remotePeer)
        time1 <- service.currentTimeMillis
      yield assert(time1 - time0 >= config.requestTimeout.toMillis)
  }

  it should "complete as soon as there's a ping" in test {
    new Fixture:
      override lazy val config = defaultConfig.copy(
        requestTimeout = 1.second
      )
      override val test = for
        _ <- service.initBond(remotePeer)
        time0 <- service.currentTimeMillis
        waiting <- service.awaitPing(remotePeer).start
        pingReceived <- stateRef.get.map { state =>
          state.bondingResultsMap(remotePeer).pingReceived
        }
        _ <- pingReceived.complete(())
        _ <- waiting.join
        time1 <- service.currentTimeMillis
      yield assert(time1 - time0 < config.requestTimeout.toMillis)
  }

  behavior of "completePing"

  it should "complete the expected ping" in test {
    new Fixture:
      override val test = for
        _ <- service.initBond(remotePeer)
        pingReceived <- stateRef.get.map { state =>
          state.bondingResultsMap(remotePeer).pingReceived
        }
        _ <- service.completePing(remotePeer)
        _ <- pingReceived.get.timeout(1.second)
      yield
      // It would time out if it wasn't completed.
      succeed
  }

  it should "ignore subsequent pings" in test {
    new Fixture:
      override val test = for
        _ <- service.initBond(remotePeer)
        _ <- service.completePing(remotePeer)
        _ <- service.completePing(remotePeer)
      yield
      // It's enough that it didn't fail due to multiple completions.
      succeed
  }

  it should "ignore peers which weren't expected" in test {
    new Fixture:
      override val test =
        for _ <- service.completePing(remotePeer)
        yield succeed
  }

  behavior of "bond"

  it should "not try to bond if already bonded" in test {
    new Fixture:
      override val test = for
        _ <- stateRef.update { state =>
          state.withLastPongTimestamp(remotePeer, System.currentTimeMillis)
        }
        bonded <- service.bond(remotePeer)
      yield bonded shouldBe true
  }

  trait BondingFixture extends Fixture:
    override lazy val rpc = unimplementedRPC.copy(
      ping = _ => _ => IO.pure(Some(None)),
      enrRequest = _ => _ => IO.pure(Some(remoteENR))
    )

  it should "consider a peer bonded if it responds to a ping" in test {
    new BondingFixture:
      override val test = for
        bonded <- service.bond(remotePeer)
        state <- stateRef.get
      yield
        bonded shouldBe true
        state.bondingResultsMap should not contain key(remotePeer)
        (state.lastPongTimestampMap should contain).key(remotePeer)
  }

  it should "not consider a peer bonded if it doesn't respond to a ping" in test {
    new BondingFixture:
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(None)
      )
      override val test = for
        bonded <- service.bond(remotePeer)
        state <- stateRef.get
      yield
        bonded shouldBe false
        state.bondingResultsMap should not contain key(remotePeer)
        state.lastPongTimestampMap should not contain key(remotePeer)
  }

  it should "wait for a ping to arrive from the other party" in test {
    new BondingFixture:
      override lazy val config = defaultConfig.copy(
        requestTimeout = 5.seconds
      )
      override val test = for
        time0 <- service.currentTimeMillis
        bonding <- service.bond(remotePeer).start
        // Simulating a Ping from the remote.
        _ <- service.completePing(remotePeer).delayBy(50.millis)
        bonded <- bonding.joinWithNever
        time1 <- service.currentTimeMillis
      yield
        bonded shouldBe true
        // We shouldn't need to wait for a full timeout since the
        // ping from the remote peer should arrive quicker.
        assert(time1 - time0 < config.requestTimeout.toMillis)
  }

  it should "fetch the ENR once bonded" in test {
    new BondingFixture:
      override val test = for
        _ <- service.bond(remotePeer)
        // The ENR fetch runs in the background; wait for it to land in the state.
        state <- AwaitCondition.until(stateRef.get)(_.enrMap.contains(remotePublicKey))
      yield
        state.enrMap(remotePublicKey) shouldBe remoteENR
        state.nodeMap(remotePublicKey) shouldBe remoteNode
  }

  it should "remove the peer if the bond fails" in test {
    new BondingFixture:
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(None)
      )
      override val test = for
        _ <- stateRef.update {
          _.withEnrAndAddress(remotePeer, remoteENR, remoteNode.address)
            .withLastPongTimestamp(remotePeer, System.currentTimeMillis - config.bondExpiration.toMillis * 2)
        }
        _ <- service.bond(remotePeer)
        state <- stateRef.get
      yield
        state.enrMap should not contain key(remotePublicKey)
        state.lastPongTimestampMap should not contain key(remotePeer)
  }

  behavior of "maybeFetchEnr"

  it should "not fetch if the record we have is at least as new" in test {
    new Fixture:
      override val test = for
        _ <- stateRef.update(_.withEnrAndAddress(remotePeer, remoteENR, remoteNode.address))
        _ <- service.maybeFetchEnr(remotePeer, Some(remoteENR.content.seq))
      yield succeed // Would have failed if it called the RPC.
  }

  it should "fetch if the address changed" in test {
    new Fixture:
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ => _ => IO.pure(Some(remoteENR))
      )
      val previousAddress = aRandomAddress()
      val previousNode = makeNode(remotePublicKey, previousAddress)
      // Say it had the same ENR SEQ, but a different address.
      val previousEnr = EthereumNodeRecord.fromNode(previousNode, remotePrivateKey, seq = remoteENR.content.seq).require
      val previousPeer = Peer(remotePublicKey, previousAddress)

      override val test = for
        // Pretend we know of a different address for this node.
        _ <- stateRef.update {
          _.withEnrAndAddress(previousPeer, previousEnr, previousNode.address)
        }
        _ <- service.maybeFetchEnr(remotePeer, Some(previousEnr.content.seq))
        state <- stateRef.get
      yield state.enrMap(remotePublicKey) shouldBe remoteENR
  }

  behavior of "fetchEnr"

  it should "only initiate one fetch at a time" in test {
    new Fixture:
      val callCount = new java.util.concurrent.atomic.AtomicInteger(0)

      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ =>
          _ =>
            IO.delay {
              callCount.incrementAndGet()
              Some(remoteENR)
            }.delayBy(100.millis) // Delay so the first is still running when the second is started.
      )

      override val test =
        for _ <- List.fill(5)(service.fetchEnr(remotePeer)).parSequence
        yield callCount.get() shouldBe 1
  }

  it should "update the ENR, node maps and the k-buckets" in test {
    new Fixture:
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ => _ => IO.pure(Some(remoteENR))
      )
      override val test = for
        _ <- service.fetchEnr(remotePeer)
        state <- stateRef.get
      yield
        state.fetchEnrMap should not contain key(remotePeer)
        (state.nodeMap should contain).key(remotePeer.id)
        state.enrMap(remotePeer.id) shouldBe remoteENR
        state.kBuckets.contains(remotePeer) shouldBe true
  }

  it should "remove the node if the ENR signature validation fails" in test {
    new Fixture:
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ => _ => IO.pure(Some(remoteENR.copy(signature = Signature(remoteENR.signature.value.reverse))))
      )
      override val test = for
        _ <- stateRef.update(_.withEnrAndAddress(remotePeer, remoteENR, remoteNode.address))
        _ <- service.fetchEnr(remotePeer)
        state <- stateRef.get
      yield
        state.fetchEnrMap should not contain key(remotePeer)
        state.nodeMap should not contain key(remotePeer.id)
        state.enrMap should not contain key(remotePeer.id)
  }

  it should "not remove the bonded status if the ENR fetch fails" in test {
    new Fixture:
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ => _ => IO.pure(None)
      )
      override val test = for
        _ <- stateRef.update(_.withLastPongTimestamp(remotePeer, System.currentTimeMillis))
        _ <- service.fetchEnr(remotePeer)
        state <- stateRef.get
      yield (state.lastPongTimestampMap should contain).key(remotePeer)
  }

  class NetworkIdFixture(
      maybeLocalNetwork: Option[String],
      maybeRemoteNetwork: Option[String],
      isCompatible: Boolean
  ) extends Fixture:

    override lazy val tags =
      maybeLocalNetwork.map(NetworkId(_)).toList

    override lazy val remoteENR =
      val attrs = maybeRemoteNetwork.flatMap(NetworkId(_).toAttr).toList
      EthereumNodeRecord
        .fromNode(remoteNode, remotePrivateKey, seq = 1, attrs*)
        .require

    override lazy val rpc = unimplementedRPC.copy(
      ping = _ => _ => IO.pure(Some(None)),
      enrRequest = _ => _ => IO.pure(Some(remoteENR))
    )

    override def test =
      for maybeEnr <- service.fetchEnr(remotePeer)
      yield maybeEnr.isDefined shouldBe isCompatible

  it should "reject the ENR if remote network doesn't match the local one" in test {
    new NetworkIdFixture("test-network".some, "other-network".some, isCompatible = false)
  }

  it should "reject the ENR if remote network is missing when the local is set" in test {
    new NetworkIdFixture("test-network".some, none, isCompatible = false)
  }

  it should "accept the ENR if remote network matches the local one" in test {
    new NetworkIdFixture("test-network".some, "test-network".some, isCompatible = true)
  }

  it should "accept the ENR if remote network is set but the local one isn't" in test {
    new NetworkIdFixture(none, "test-network".some, isCompatible = true)
  }

  it should "accept the ENR if remote and the local networks are both empty" in test {
    new NetworkIdFixture(none, none, isCompatible = true)
  }

  behavior of "storePeer"

  trait FullBucketFixture extends Fixture:
    override lazy val config = defaultConfig.copy(
      kademliaBucketSize = 1
    )
    // Make two peers that don't share the first bit in their Kademlia ID with the local one.
    // These will share the same k-bucket.
    def makePeerInFirstBucket: (Peer[InetSocketAddress], EthereumNodeRecord, Node.Address) =
      val (publicKey, privateKey) = sigalg.newKeyPair
      if Node.kademliaId(publicKey).value(0) == Node.kademliaId(localPublicKey).value(0) then makePeerInFirstBucket
      else
        val address = aRandomAddress()
        val node = makeNode(publicKey, address)
        val peer = Peer(publicKey, address)
        val enr = EthereumNodeRecord.fromNode(node, privateKey, seq = 1).require
        (peer, enr, node.address)
    val peer1 = makePeerInFirstBucket
    val peer2 = makePeerInFirstBucket

    def responds: Boolean

    // We'll try to ping the first peer.
    override lazy val rpc = unimplementedRPC.copy(
      ping = _ => _ => IO.pure(if responds then Some(None) else None)
    )
    override val test = for
      _ <- stateRef.update(
        _.withEnrAndAddress(peer1._1, peer1._2, peer1._3)
      )
      _ <- service.storePeer(peer2._1, peer2._2, peer2._3)
      state <- stateRef.get
    yield
      // If the existing peer didn't respond, forget them completely.
      state.nodeMap.contains(peer1._1.id) shouldBe responds
      state.enrMap.contains(peer1._1.id) shouldBe responds
      state.kBuckets.contains(peer1._1) shouldBe responds

      // Add the new ENR of the peer regardless of the existing.
      state.nodeMap.contains(peer2._1.id) shouldBe true
      state.enrMap.contains(peer2._1.id) shouldBe true
      // Only use them for routing if the existing got evicted.
      state.kBuckets.contains(peer2._1) shouldBe !responds

  it should "evict the oldest peer if the bucket is full and the peer is not responding" in test {
    new FullBucketFixture:
      val responds = false
  }

  it should "not evict the oldest peer if it still responds" in test {
    new FullBucketFixture:
      val responds = true
  }

  behavior of "ping"

  it should "respond with the ENR sequence but not bond with the caller before enrollment" in test {
    new Fixture:
      override val test = for
        hasEnrolled <- stateRef.get.map(_.hasEnrolled)
        maybeEnrSeq <- service.ping(remotePeer)(None)
        // Shouldn't start bonding, but in case it does, wait until it finishes.
        _ <- stateRef.get.flatMap(_.bondingResultsMap.get(remotePeer).fold(IO.unit)(_.pongReceived.get.void))
        state <- stateRef.get
      yield
        hasEnrolled shouldBe false
        maybeEnrSeq shouldBe Some(Some(localENR.content.seq))
        state.nodeMap should not contain key(remotePeer.id)
        state.enrMap should not contain key(remotePeer.id)
        state.lastPongTimestampMap should not contain key(remotePeer)
  }

  it should "respond with the ENR sequence and bond with the caller after enrollment" in test {
    new Fixture:
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ => _ => IO.pure(Some(remoteENR))
      )
      override val test = for
        _ <- stateRef.update(_.setEnrolled)
        maybeEnrSeq <- service.ping(remotePeer)(None)
        // Bonding and the ENR fetch are `.start`ed in the background after the Pong is returned, so the state may not
        // have a bonding entry yet. Wait for the outcome itself instead of for an entry that may not exist.
        state <- AwaitCondition.until(stateRef.get)(s =>
          s.enrMap.contains(remotePeer.id) && s.lastPongTimestampMap.contains(remotePeer)
        )
      yield
        maybeEnrSeq shouldBe Some(Some(localENR.content.seq))
        state.nodeMap(remotePeer.id) shouldBe remoteNode
        state.enrMap(remotePeer.id) shouldBe remoteENR
        (state.lastPongTimestampMap should contain).key(remotePeer)
  }

  behavior of "findNode"

  it should "not respond to unbonded peers" in test {
    new Fixture:
      override val test =
        for maybeResponse <- service.findNode(remotePeer)(remotePublicKey)
        yield maybeResponse shouldBe empty
  }

  it should "return peers for who we have an ENR record" in test {
    new Fixture:
      val caller =
        val (callerPublicKey, _) = sigalg.newKeyPair
        val callerAddress = aRandomAddress()
        Peer(callerPublicKey, callerAddress)

      override val test = for
        // Pretend we are bonded with the caller and know about the remote node.
        _ <- stateRef.update {
          _.withLastPongTimestamp(caller, System.currentTimeMillis)
            .withEnrAndAddress(remotePeer, remoteENR, remoteNode.address)
        }
        maybeNodes <- service.findNode(caller)(remotePublicKey)
      yield
        maybeNodes should not be empty
        // The caller is asking for the closest nodes to itself and we know about
        // the local node and the remote node, so we should return those two.
        maybeNodes.get should have size 2
  }

  behavior of "enrRequest"

  it should "not respond to unbonded peers" in test {
    new Fixture:
      override val test =
        for maybeResponse <- service.enrRequest(remotePeer)(())
        yield maybeResponse shouldBe empty
  }

  it should "respond with the local ENR record" in test {
    new Fixture:
      override val test = for
        _ <- stateRef.update {
          _.withLastPongTimestamp(remotePeer, System.currentTimeMillis)
        }
        maybeResponse <- service.enrRequest(remotePeer)(())
      yield maybeResponse shouldBe Some(localENR)
  }

  behavior of "lookup"

  trait LookupFixture extends Fixture:
    val (targetPublicKey, _) = sigalg.newKeyPair

    def expectedTarget: Option[PublicKey] = Some(targetPublicKey)

    def newRandomNode =
      val (publicKey, privateKey) = sigalg.newKeyPair
      val address = aRandomAddress()
      val node = makeNode(publicKey, address)
      val enr = EthereumNodeRecord.fromNode(node, privateKey, seq = 1).require
      node -> enr

    val randomNodes = List.fill(config.kademliaBucketSize * 2)(newRandomNode)

    override lazy val config = defaultConfig.copy(
      requestTimeout = 50.millis // To not wait for pings during bonding.
    )

    override lazy val rpc = unimplementedRPC.copy(
      ping = _ => _ => IO.pure(Some(None)),
      enrRequest = peer =>
        _ =>
          IO.pure {
            ((remoteNode -> remoteENR) +: randomNodes).find(_._1.id == peer.id).map(_._2)
          },
      findNode = _ =>
        (targetPublicKey: PublicKey) =>
          IO.delay {
            expectedTarget.foreach(targetPublicKey shouldBe _)
          } >>
            IO.pure {
              // Every peer returns some random subset of the nodes we prepared.
              Some(Random.shuffle(randomNodes).take(config.kademliaBucketSize).map(_._1))
            }
    )

    def addRemotePeer = stateRef.update {
      _.withEnrAndAddress(remotePeer, remoteENR, remoteNode.address)
    }

  it should "bond with nodes during recursive lookups before contacting them" in test {
    new LookupFixture:
      override val test = for
        _ <- addRemotePeer
        _ <- service.lookup(targetPublicKey)
        state <- stateRef.get
      yield
        (state.lastPongTimestampMap should contain).key(remotePeer)
        assert(state.lastPongTimestampMap.size > 1)
  }

  it should "bond before accepting returned neighbors as new closest" in test {
    new LookupFixture:
      // Return nodes which are really close to the target but don't exist and cannot be pinged.
      val nonExistingNodes = List.fill(config.kademliaBucketSize) {
        newRandomNode._1.copy(id = targetPublicKey)
      }

      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(None),
        findNode = _ => _ => IO.pure(Some(nonExistingNodes))
      )

      override val test = for
        // Add all the known nodes as bonded so they don't have to be pinged.
        _ <- randomNodes.traverse { case (node, enr) =>
          stateRef.update { state =>
            val peer = Peer(node.id, nodeAddressToInetSocketAddress(node.address))
            state.withEnrAndAddress(peer, enr, node.address).withLastPongTimestamp(peer, System.currentTimeMillis)
          }
        }
        // If they all return non-existing nodes and we eagerly consider those closest,
        // then try to ping, we won't have anything left to return.
        closest <- service.lookup(targetPublicKey)
      yield
        closest.size shouldBe config.kademliaBucketSize
        Inspectors.forAll(closest) { node =>
          nonExistingNodes should not contain (node)
        }
  }

  it should "return the k closest nodes to the target" in test {
    new LookupFixture:
      val allNodes = List(localNode -> localENR, remoteNode -> remoteENR) ++ randomNodes

      val targetId = Node.kademliaId(targetPublicKey)
      val expectedNodes = allNodes
        .map(_._1)
        .sortBy(node => Xor.d(node.kademliaId.value, targetId.value))
        .take(config.kademliaBucketSize)

      override val test = for
        _ <- addRemotePeer
        closestNodes <- service.lookup(targetPublicKey)
      yield (closestNodes should contain).theSameElementsInOrderAs(expectedNodes)
  }

  it should "fetch the ENR records of the nodes encountered" in test {
    new LookupFixture:
      override val test = for
        _ <- addRemotePeer
        _ <- service.lookup(targetPublicKey)
        fetching <- stateRef.get.map {
          _.fetchEnrMap.values.toList.map(_.get)
        }
        _ <- fetching.sequence
        state <- stateRef.get
      yield
        assert(state.enrMap.size > 2)
        Inspectors.forAtLeast(1, randomNodes.map(_._1)) { node =>
          (state.enrMap should contain).key(node.id)
        }
  }

  it should "filter out invalid relay IPs" in test {
    new Fixture:
      val localNodes = List.fill(config.kademliaBucketSize) {
        val (publicKey, privateKey) = sigalg.newKeyPair
        val address = aRandomAddress()
        val node = makeNode(publicKey, address)
        val enr = EthereumNodeRecord.fromNode(node, privateKey, seq = 1).require
        node -> enr
      }

      val remoteNodes = List.range(0, config.kademliaBucketSize).map { i =>
        val (publicKey, privateKey) = sigalg.newKeyPair
        val address = new InetSocketAddress("140.82.121.4", 40000 + i)
        val node = makeNode(publicKey, address)
        val enr = EthereumNodeRecord.fromNode(node, privateKey, seq = 1).require
        node -> enr
      }

      val nodes = localNodes ++ remoteNodes

      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = peer => _ => IO.pure(nodes.find(_._1.id == peer.id).map(_._2)),
        // Return a mix of remote and local nodes.
        findNode = _ => _ => IO.pure(Some(Random.shuffle(nodes).take(config.kademliaBucketSize).map(_._1)))
      )

      override val test = for
        _ <- stateRef.update { state =>
          // Add the first remote peer to our database.
          val (node, enr) = remoteNodes.head
          val peer = Peer[InetSocketAddress](node.id, nodeAddressToInetSocketAddress(node.address))
          state.withEnrAndAddress(peer, enr, node.address)
        }
        // Looking up will have to use the remote peer.
        // While it gives us local addresses we should not return them from the lookup.
        closest <- service.lookup(sigalg.newKeyPair._1)
      yield
        closest should not be empty
        Inspectors.forAll(closest) { node =>
          localNodes.map(_._1) should not contain node
        }
  }

  behavior of "lookupRandom"

  it should "lookup a random node" in test {
    new LookupFixture:
      override val expectedTarget = None

      override val test = for
        _ <- addRemotePeer
        _ <- service.lookupRandom
        state <- stateRef.get
      yield
      // We should bond with nodes along the way, so in the end there should
      // be more pinged nodes than just the remote we started with.
      state.lastPongTimestampMap.size should be > 1
  }

  behavior of "enroll"

  it should "perform a self-lookup with the bootstrap nodes" in test {
    new LookupFixture:
      override val expectedTarget = Some(localNode.id)

      override lazy val config = defaultConfig.copy(
        knownPeers = Set(remoteNode)
      )

      override val test = for
        enrolled <- service.enroll
        state <- stateRef.get
      yield
        enrolled shouldBe true
        state.lastPongTimestampMap.size should be > 1
  }

  it should "return false if it cannot retrieve any ENRs" in test {
    new Fixture:
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ => _ => IO.pure(None)
      )

      override lazy val config = defaultConfig.copy(
        knownPeers = Set(remoteNode)
      )

      override val test = for
        enrolled <- service.enroll
        state <- stateRef.get
      yield
        enrolled shouldBe false
        (state.lastPongTimestampMap should contain).key(remotePeer)
  }

  "The search in the background" should "go on after a lookup, or enrolment, that failed" in {
    val attempts = new AtomicInteger(0)
    val (publicKey, privateKey) = sigalg.newKeyPair
    given failing: SigAlg = new MockSigAlg:
      // Each lookup of a random target asks for one.
      override def newKeyPair =
        attempts.incrementAndGet()
        throw new IllegalStateException("no randomness")
    val failure = IO.raiseError(new java.io.IOException("no network"))
    val network = new DiscoveryNetwork[InetSocketAddress]:
      override def startHandling(handler: DiscoveryRPC[Peer[InetSocketAddress]]) = Deferred[IO, Unit]
      override val ping = _ => _ => failure
      override val findNode = _ => _ => failure
      override val enrRequest = _ => _ => failure
    val address = aRandomAddress()
    def node(key: PublicKey) = Node(key, Node.Address(address.getAddress, address.getPort, address.getPort))
    val program = DiscoveryService[InetSocketAddress](
      privateKey,
      node(publicKey),
      defaultConfig.copy(discoveryPeriod = 1.minute, knownPeers = Set(node(sigalg.newKeyPair._1))),
      network,
      address => new InetSocketAddress(address.ip, address.udpPort),
      enrollInBackground = true
    ).surround(IO.sleep(10.minutes))
    TestControl.executeEmbed(program).unsafeRunSync()
    attempts.get should be >= 9
  }

  it should "enrol with a bootstrap node without a TCP port, ask it for nodes, and never offer it" in test {
    new LookupFixture:
      override val expectedTarget = None

      override lazy val remoteNode =
        Node(remotePublicKey, Node.Address(remoteAddress.getAddress, remoteAddress.getPort, tcpPort = None))

      override lazy val config = defaultConfig.copy(knownPeers = Set(remoteNode))

      override val test = for
        enrolled <- service.enroll
        state <- stateRef.get
        nodes <- service.getNodes
        random <- service.getRandomNodes
        closest <- service.getClosestNodes(remotePublicKey)
      yield
        enrolled shouldBe true
        state.kBuckets.contains(remotePeer) shouldBe true
        // Only the bootstrap node could have named these.
        state.lastPongTimestampMap.size should be > 1

        nodes.map(_.id) should not contain remotePublicKey
        random.map(_.id) should not contain remotePublicKey
        closest.map(_.id) should not contain remotePublicKey
        random should not be empty

        stats.rejected(RejectReason.NoTcp) shouldBe 1
        stats.table.bootnodes shouldBe 1
        stats.table.bootnodesAnswered shouldBe 1
        stats.table.withoutTcp shouldBe 1
        stats.table.live should be > 0
        stats.lookups shouldBe 3
        stats.nodesFound should be > 0L
  }

  it should "offer a node for dialling at the public address where it answered, else at the one in its record" in test {
    new Fixture:
      override lazy val remoteAddress = new InetSocketAddress("81.1.1.1", 30303)
      private val elsewhere = Peer(remotePublicKey, new InetSocketAddress("82.2.2.2", 30303))

      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ => _ => IO.pure(Some(remoteENR)),
        findNode = _ => _ => IO.pure(Some(Nil))
      )

      // Stored as after an answer, but without the requests that bonding would send in the background.
      private def answersAt(peer: Peer[InetSocketAddress]): IO[Set[Node]] =
        service.storePeer(peer, remoteENR, remoteNode.address) >> service.getNodes

      override val test =
        for
          nodes <- answersAt(elsewhere)
          // As behind a gateway or proxy.
          throughGateway <- answersAt(Peer(remotePublicKey, new InetSocketAddress("172.17.0.1", 30303)))
          _ <- answersAt(elsewhere)
          atRecord <- answersAt(remotePeer)
          _ <- answersAt(elsewhere)
          // The lookup asks it at the address in its record too.
          closest <- service.getClosestNodes(remotePublicKey)
        yield
          def addressIn(nodes: Iterable[Node]) = nodes.find(_.id == remotePublicKey).map(_.address)
          val inRecord = remoteNode.address
          val answered = inRecord.copy(ip = elsewhere.address.getAddress)
          addressIn(nodes) shouldBe Some(answered)
          List(answered, inRecord) should contain(addressIn(closest).get)
          addressIn(throughGateway) shouldBe Some(inRecord)
          addressIn(atRecord) shouldBe Some(inRecord)
  }

  trait AnswersFromPlaces extends Fixture:
    override lazy val remoteAddress = new InetSocketAddress("81.1.1.1", 30303)
    val first = Peer(remotePublicKey, new InetSocketAddress("82.2.2.2", 30303))
    val second = Peer(remotePublicKey, new InetSocketAddress("83.3.3.3", 30303))
    @volatile var silent: Set[Peer[InetSocketAddress]] = Set.empty

    // No record is fetched again.
    override lazy val rpc = unimplementedRPC.copy(
      ping = peer => _ => IO(Option.when(!silent(peer))(None)),
      enrRequest = _ => _ => IO.pure(None)
    )

    def storedFrom(peer: Peer[InetSocketAddress]): IO[Option[InetAddress]] =
      service.storePeer(peer, remoteENR, remoteNode.address) >> dialledAt

    def pongFrom(peer: Peer[InetSocketAddress]): IO[Option[InetAddress]] =
      service.bond(peer) >> dialledAt

    def dialledAt: IO[Option[InetAddress]] =
      service.getNodes.map(_.find(_.id == remotePublicKey).map(_.address.ip))

    def ipOf(peer: Peer[InetSocketAddress]): Option[InetAddress] = Some(peer.address.getAddress)

  it should "dial a node that answered elsewhere at the address in its record once it answers from there" in test {
    new AnswersFromPlaces:
      override val test =
        for
          before <- storedFrom(first)
          after <- pongFrom(remotePeer)
          // It is bonded at the address in its record.
          later <- pongFrom(first)
        yield (before, after, later) shouldBe (ipOf(first), ipOf(remotePeer), ipOf(remotePeer))
  }

  it should "dial a node that moves where it answers now" in test {
    new AnswersFromPlaces:
      override val test =
        for
          before <- storedFrom(first)
          after <- pongFrom(second)
          _ <- IO { silent = Set(second) }
          _ <- stateRef.update(_.clearLastPongTimestamp(second))
          gone <- pongFrom(second)
        yield (before, after, gone) shouldBe (ipOf(first), ipOf(second), ipOf(remotePeer))
  }

  it should "count why records are rejected" in test {
    new Fixture:
      override lazy val tags = List(new KeyValueTag.StringEquals("eth", "ours"))

      val eth = EthereumNodeRecord.Keys.key("eth")
      def record(attrs: (ByteVector, ByteVector)*) =
        EthereumNodeRecord.fromNode(remoteNode, remotePrivateKey, seq = 1, attrs*).require
      val ours = eth -> ByteVector("ours".getBytes)
      val accepted = record(ours)
      val records = List(
        RejectReason.NoEth -> record(),
        RejectReason.ForkId -> record(eth -> ByteVector("other".getBytes)),
        RejectReason.Signature -> accepted.copy(signature = Signature(accepted.signature.value.reverse)),
        RejectReason.Address -> EthereumNodeRecord(remotePrivateKey, 1L, ours).require
      )
      val answers = Ref.unsafe[IO, List[EthereumNodeRecord]](records.map(_._2))

      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ => _ => answers.modify(rest => rest.tail -> rest.headOption)
      )

      override val test =
        for results <- records.traverse(_ => service.fetchEnr(remotePeer))
        yield
          results.flatten shouldBe empty
          Inspectors.forAll(records) { case (reason, _) => stats.rejected(reason) shouldBe 1 }
  }

  behavior of "getNode"

  it should "return the local node" in test {
    new Fixture:
      override val test =
        for node <- service.getNode(localPublicKey)
        yield node shouldBe Some(localNode)
  }

  it should "return nodes from the cache" in test {
    new Fixture:
      override val test = for
        _ <- stateRef.update(_.withEnrAndAddress(remotePeer, remoteENR, remoteNode.address))
        node <- service.getNode(remotePublicKey)
      yield node shouldBe Some(remoteNode)
  }

  it should "lookup a node remotely if not found locally" in test {
    new LookupFixture:
      override val expectedTarget = Some(randomNodes.head._1.id)

      override val test = for
        _ <- addRemotePeer
        node <- service.getNode(expectedTarget.get)
      yield node shouldBe Some(randomNodes.head._1)
  }

  behavior of "getClosestNodes"

  it should "resolve the ENR records for the lookup results" in test {
    new LookupFixture:
      // We can find an ENR only for half of the random nodes.
      // Thus the 2nd half of the random nodes should never be returned.
      val (nodesWithEnr, nodesWithoutEnr) = randomNodes.splitAt(randomNodes.size / 2)

      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        // Only return ENR for the 1st half.
        enrRequest = peer => _ => IO.pure(nodesWithEnr.find(_._1.id == peer.id).map(_._2)),
        // Random selection from the whole range, some with ENR, some without.
        findNode = _ =>
          _ =>
            IO.pure {
              Some(Random.shuffle(randomNodes).take(config.kademliaBucketSize).map(_._1))
            }
      )

      override val test = for
        _ <- addRemotePeer
        closest <- service.getClosestNodes(targetPublicKey)
      yield
        Inspectors.forAll(nodesWithoutEnr) { case (node, _) =>
          closest.contains(node) shouldBe false
        }
        Inspectors.forAtLeast(1, nodesWithEnr) { case (node, _) =>
          closest.contains(node) shouldBe true
        }
  }

  behavior of "getNodes"

  it should "return the local node among all nodes which have an ENR" in test {
    new LookupFixture:
      override val test = for
        nodes0 <- service.getNodes
        _ <- addRemotePeer
        nodes1 <- service.getNodes
        _ <- service.lookup(targetPublicKey)
        // The lookup leaves ENR fetches running in the background, so `getNodes` and the state snapshot are two reads
        // that can straddle an update. Read the pair again until they agree: once the background work settles they
        // must, and if they never do the guard in `until` fails the test.
        (nodes2, state) <- AwaitCondition.until(service.getNodes.product(stateRef.get)) { case (nodes, state) =>
          nodes.size == state.enrMap.size
        }
      yield
        nodes0 shouldBe Set(localNode)
        nodes1 shouldBe Set(localNode, remoteNode)
        nodes2 should contain(localNode)
        nodes2.size shouldBe state.enrMap.size
  }

  behavior of "addNode"

  it should "try to fetch the ENR of the node" in test {
    new Fixture:
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ => _ => IO.pure(Some(remoteENR))
      )
      override val test = for
        _ <- service.addNode(remoteNode)
        state <- stateRef.get
      yield
        (state.lastPongTimestampMap should contain).key(remotePeer)
        (state.enrMap should contain).key(remotePublicKey)
  }

  behavior of "removeNode"

  it should "remove bonded or unbonded nodes from the cache" in test {
    new Fixture:
      override val test = for
        _ <- stateRef.update(
          _.withEnrAndAddress(remotePeer, remoteENR, remoteNode.address)
            .withLastPongTimestamp(remotePeer, System.currentTimeMillis())
        )
        _ <- service.removeNode(remotePublicKey)
        state <- stateRef.get
      yield
        state.enrMap should not contain key(remotePublicKey)
        state.nodeMap should not contain key(remotePublicKey)
        state.lastPongTimestampMap should not contain key(remotePeer)
        state.kBuckets.contains(remotePeer) shouldBe false
  }

  it should "not remove the local node" in test {
    new Fixture:
      override val test = for
        _ <- service.removeNode(localPublicKey)
        state <- stateRef.get
      yield
        (state.enrMap should contain).key(localPublicKey)
        (state.nodeMap should contain).key(localPublicKey)
        state.kBuckets.contains(localPeer) shouldBe true
  }

  behavior of "updateExternalAddress"

  it should "update the address of the local node and increment the ENR sequence" in test {
    new Fixture:
      val newIP = InetAddress.getByName("192.0.2.1")

      override val test = for
        _ <- service.updateExternalAddress(newIP)
        state <- stateRef.get
      yield
        state.node.address.ip shouldBe newIP
        state.enr.content.seq shouldBe (localENR.content.seq + 1)
  }

  it should "ping existing peers with the new ENR seq" in test {
    new Fixture:
      val newIP = InetAddress.getByName("192.0.2.1")

      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None))
      )

      override val test = for
        // Seed a pong timestamp a second in the past: the ping stores the current millisecond, which can equal
        // a `time0` read in the same millisecond, and then `> time0` would never hold.
        time0 <- service.currentTimeMillis.map(_ - 1000)
        _ <- stateRef.update {
          _.withLastPongTimestamp(remotePeer, time0)
        }
        _ <- service.updateExternalAddress(newIP)
        // The pings run in the background; wait until the new Pong timestamp lands.
        state <- AwaitCondition.until(stateRef.get)(_.lastPongTimestampMap(remotePeer) > time0)
      yield state.lastPongTimestampMap(remotePeer) should be > time0
  }

  behavior of "updateLocalAttrs"

  private val ethKey = EthereumNodeRecord.Keys.key("eth")
  private val ethV1 = scodec.bits.ByteVector(1, 2, 3)
  private val ethV2 = scodec.bits.ByteVector(4, 5, 6)

  it should "add the attribute, increment the sequence and re-sign" in test {
    new Fixture:
      override val test = for
        changed <- service.updateLocalAttrs(ethKey -> ethV1)
        state <- stateRef.get
      yield
        changed shouldBe true
        state.enr.content.seq shouldBe (localENR.content.seq + 1)
        state.enr.content.attrs.get(ethKey) shouldBe Some(ethV1)
        state.enrMap(state.node.id) shouldBe state.enr
        EthereumNodeRecord.validateSignature(state.enr, localPublicKey).require shouldBe true
  }

  it should "leave the ENR and sequence alone when the value is unchanged" in test {
    new Fixture:
      override val test = for
        _ <- service.updateLocalAttrs(ethKey -> ethV1)
        s1 <- stateRef.get
        changed <- service.updateLocalAttrs(ethKey -> ethV1)
        s2 <- stateRef.get
      yield
        changed shouldBe false
        s2.enr shouldBe s1.enr
  }

  it should "replace a changed value with a further sequence bump, and publish it" in test {
    new Fixture:
      val published = new java.util.concurrent.atomic.AtomicReference[Option[Long]](None)
      override lazy val service = new DiscoveryService.ServiceImpl[InetSocketAddress](
        localPrivateKey,
        config,
        rpc,
        stateRef,
        toAddress = nodeAddressToInetSocketAddress,
        enrFilter = KeyValueTag.toFilter(tags),
        onLocalEnrChanged = e => IO(published.set(Some(e.content.seq)))
      )
      override val test = for
        _ <- service.updateLocalAttrs(ethKey -> ethV1)
        _ <- service.updateLocalAttrs(ethKey -> ethV2)
        state <- stateRef.get
      yield
        state.enr.content.seq shouldBe (localENR.content.seq + 2)
        state.enr.content.attrs.get(ethKey) shouldBe Some(ethV2)
        published.get shouldBe Some(localENR.content.seq + 2)
  }

  it should "ignore predefined keys" in test {
    new Fixture:
      override val test = for
        changed <- service.updateLocalAttrs(EthereumNodeRecord.Keys.udp -> ethV1)
        state <- stateRef.get
      yield
        changed shouldBe false
        state.enr shouldBe localENR
  }

  it should "ping bonded peers with the new ENR seq" in test {
    new Fixture:
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None))
      )

      override val test = for
        // A second in the past, as in the updateExternalAddress case: the ping stores the current millisecond.
        time0 <- service.currentTimeMillis.map(_ - 1000)
        _ <- stateRef.update(_.withLastPongTimestamp(remotePeer, time0))
        _ <- service.updateLocalAttrs(ethKey -> ethV1)
        state <- AwaitCondition.until(stateRef.get)(_.lastPongTimestampMap(remotePeer) > time0)
      yield state.lastPongTimestampMap(remotePeer) should be > time0
  }

  it should "move the published seq (the sync Pong's) with each rotation" in test {
    new Fixture:
      val ref = new java.util.concurrent.atomic.AtomicReference[Option[Long]](None)
      override lazy val service = new DiscoveryService.ServiceImpl[InetSocketAddress](
        localPrivateKey,
        config,
        rpc,
        stateRef,
        toAddress = nodeAddressToInetSocketAddress,
        enrFilter = KeyValueTag.toFilter(tags),
        onLocalEnrChanged = e => IO(DiscoveryService.publishEnrSeq(ref, e.content.seq))
      )
      override val test = for
        _ <- service.updateLocalAttrs(ethKey -> ethV1)
        _ <- service.updateExternalAddress(InetAddress.getByName("192.0.2.1"))
      yield ref.get shouldBe Some(localENR.content.seq + 2)
  }

  it should "never lower the published seq" in test {
    new Fixture:
      val ref = new java.util.concurrent.atomic.AtomicReference[Option[Long]](None)
      override val test = IO {
        DiscoveryService.publishEnrSeq(ref, 6)
        DiscoveryService.publishEnrSeq(ref, 5)
        ref.get shouldBe Some(6L)
      }
  }

  it should "be kept by updateExternalAddress" in test {
    new Fixture:
      override val test = for
        _ <- service.updateLocalAttrs(ethKey -> ethV1)
        _ <- service.updateExternalAddress(InetAddress.getByName("192.0.2.1"))
        state <- stateRef.get
      yield
        state.enr.content.seq shouldBe (localENR.content.seq + 2)
        state.enr.content.attrs.get(ethKey) shouldBe Some(ethV1)
  }

  behavior of "initialEnrSeq"

  it should "seed from the wall clock, not the monotonic clock (B-708)" in {
    val run = for
      before <- IO(System.currentTimeMillis())
      seed <- DiscoveryService.initialEnrSeq
      after <- IO(System.currentTimeMillis())
    yield
      seed should be >= before
      seed should be <= after
    run.unsafeToFuture()
  }

  it should "seed a later start above an earlier one by the wall-clock millis between them" in {
    // A restart begins above the previous run's last seq only while that run made fewer ENR changes than the
    // milliseconds it lasted (one per change); fukuii keeps no seq store to close the rest (B-727). This pins the
    // property the seed gives: it advances with the wall clock, by at least the time that passed.
    val run = for
      first <- DiscoveryService.initialEnrSeq
      _ <- IO.sleep(50.millis)
      second <- DiscoveryService.initialEnrSeq
    yield (second - first) should be >= 50L
    run.unsafeToFuture()
  }

  it should "leave every ENR change strictly above the one before within a run" in test {
    new Fixture:
      override val test = for
        s0 <- stateRef.get.map(_.enr.content.seq)
        _ <- service.updateLocalAttrs(ethKey -> ethV1)
        s1 <- stateRef.get.map(_.enr.content.seq)
        _ <- service.updateLocalAttrs(ethKey -> ethV2)
        s2 <- stateRef.get.map(_.enr.content.seq)
        _ <- service.updateExternalAddress(InetAddress.getByName("192.0.2.1"))
        s3 <- stateRef.get.map(_.enr.content.seq)
      yield List(s0, s1, s2, s3).sliding(2).forall { case List(a, b) => b > a } shouldBe true
  }

  behavior of "getLocalNode"

  it should "return the latest local node record" in test {
    new Fixture:
      override val test =
        for node <- service.getLocalNode
        yield node shouldBe localNode
  }

  behavior of "withTouch"

  it should "not touch a peer not already in the k-table" in test {
    new Fixture:
      override val test = for
        state0 <- stateRef.get
        state1 = state0.withTouch(remotePeer)
        state2 = state1.withEnrAndAddress(remotePeer, remoteENR, remoteNode.address)
        _ <- IO.sleep(1.milli) // If we're too quick then TimeSet will assign the same timestamp.
        state3 = state2.withTouch(remotePeer)
      yield
        state0.kBuckets.contains(remotePeer) shouldBe false
        state1.kBuckets.contains(remotePeer) shouldBe false
        state2.kBuckets.contains(remotePeer) shouldBe true

        val (_, bucket2) = state2.kBuckets.getBucket(remotePeer)
        val (_, bucket3) = state3.kBuckets.getBucket(remotePeer)
        (bucket2.timestamps should not).equal(bucket3.timestamps)
  }

object DiscoveryServiceSpec:
  // Bring DefaultCodecs' given instances (Codec[Content], etc.) into scope.
  // Scala 3 wildcard imports do NOT carry given/implicit instances by default.
  import DefaultCodecs.given
  import com.chipprbots.scalanet.discovery.crypto.SigAlg

  implicit val sigalg: SigAlg = new MockSigAlg()

  /** Placeholder implementation that throws if any RPC method is called. */
  case class StubDiscoveryRPC(
      ping: Peer[InetSocketAddress] => Option[Long] => IO[Option[Option[Long]]] = _ =>
        _ => sys.error("Didn't expect to call ping"),
      findNode: Peer[InetSocketAddress] => PublicKey => IO[Option[Seq[Node]]] = _ =>
        _ => sys.error("Didn't expect to call findNode"),
      enrRequest: Peer[InetSocketAddress] => Unit => IO[Option[EthereumNodeRecord]] = _ =>
        _ => sys.error("Didn't expect to call enrRequest")
  ) extends DiscoveryRPC[Peer[InetSocketAddress]]

  val unimplementedRPC = StubDiscoveryRPC()

  val defaultConfig = DiscoveryConfig.default.copy(
    requestTimeout = 100.millis,
    subnetLimitPrefixLength = 0
  )

  trait Fixture:
    def test: IO[Assertion]

    implicit val sigAlg: com.chipprbots.scalanet.discovery.crypto.SigAlg = sigalg

    def makeNode(publicKey: PublicKey, address: InetSocketAddress) =
      Node(publicKey, Node.Address(address.getAddress, address.getPort, address.getPort))

    lazy val (localPublicKey, localPrivateKey) = sigalg.newKeyPair
    lazy val localAddress: InetSocketAddress = aRandomAddress()
    lazy val localNode = makeNode(localPublicKey, localAddress)
    lazy val localPeer: Peer[InetSocketAddress] = Peer(localPublicKey, localAddress)
    lazy val localENR = EthereumNodeRecord.fromNode(localNode, localPrivateKey, seq = 1).require

    lazy val remoteAddress: InetSocketAddress = aRandomAddress()
    lazy val (remotePublicKey, remotePrivateKey) = sigalg.newKeyPair
    lazy val remoteNode = makeNode(remotePublicKey, remoteAddress)
    lazy val remotePeer: Peer[InetSocketAddress] = Peer(remotePublicKey, remoteAddress)
    lazy val remoteENR = EthereumNodeRecord.fromNode(remoteNode, remotePrivateKey, seq = 1).require

    lazy val stateRef = Ref.unsafe[IO, DiscoveryService.State[InetSocketAddress]](
      DiscoveryService.State[InetSocketAddress](localNode, localENR, SubnetLimits.fromConfig(config))
    )

    lazy val config: DiscoveryConfig = defaultConfig

    lazy val rpc = unimplementedRPC

    lazy val tags: List[KeyValueTag] = Nil

    lazy val stats = new DiscoveryStats

    // Only using `new` for testing, normally we'd use it as a Resource with `apply`.
    lazy val service = new DiscoveryService.ServiceImpl[InetSocketAddress](
      localPrivateKey,
      config,
      rpc,
      stateRef,
      toAddress = nodeAddressToInetSocketAddress,
      enrFilter = KeyValueTag.toFilter(tags),
      stats = stats
    )

  def nodeAddressToInetSocketAddress(address: Node.Address): InetSocketAddress =
    new InetSocketAddress(address.ip, address.udpPort)
