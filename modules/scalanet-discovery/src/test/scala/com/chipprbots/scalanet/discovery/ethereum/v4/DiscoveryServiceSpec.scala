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
import scodec.bits.{BitVector, ByteVector}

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

  it should "ask again if it has just bonded and the first request came before the peer knew of the bond" in {
    // How long the peer takes to note our PONG, whether we had a bond, and how often we ask until there is an answer.
    val cases = Table(
      ("bonded", "peer needs", "requests", "has record"),
      (false, 100.millis, 2, true),
      (false, 1.hour, 2, false),
      (true, 1.hour, 1, false)
    )
    forAll(cases) { (isBonded, needs, expected, hasRecord) =>
      val fixture = new Fixture:
        val requests = new AtomicInteger(0)
        override lazy val config = defaultConfig.copy(requestTimeout = 3.seconds)
        override lazy val rpc = unimplementedRPC.copy(
          ping = _ => _ => IO.pure(Some(None)),
          enrRequest = _ =>
            _ =>
              // It ignores a request until it has noted the bond, and we wait in vain.
              IO(requests.incrementAndGet()) >> IO.monotonic.flatMap(now =>
                if now > config.requestTimeout + needs then IO.pure(Some(remoteENR))
                else IO.sleep(config.requestTimeout).as(None)
              )
        )
        override val test = for
          now <- service.currentTimeMillis
          _ <- stateRef.update(_.withLastPongTimestamp(remotePeer, now)).whenA(isBonded)
          record <- service.fetchEnr(remotePeer)
          state <- stateRef.get
        yield
          record shouldBe Option.when(hasRecord)(remoteENR)
          state.nodeMap.contains(remotePeer.id) shouldBe hasRecord
          state.fetchEnrMap shouldBe empty
          requests.get shouldBe expected
      TestControl.executeEmbed(fixture.test).unsafeRunSync()
    }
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
        // Not ourselves: the caller knows us.
        maybeNodes.get shouldBe List(remoteNode)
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
      val allNodes = (remoteNode -> remoteENR) :: randomNodes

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
        assert(state.enrMap.size > 1)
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
      publicKey,
      () => EthereumNodeRecord.fromNode(node(publicKey), privateKey, seq = 1).require,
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
        stats.table.remembered.keySet shouldBe DiscoveryStats.RememberedByV4.toSet
        stats.table.remembered("bonds") should be > 0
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
        RejectReason.Signature -> accepted.copy(signature = Signature(accepted.signature.value.reverse))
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

  it should "keep a node whose record names no address it can have, where it answered" in test {
    new Fixture:
      override lazy val remoteAddress = new InetSocketAddress("81.1.1.1", 30305)
      val withoutAddress = EthereumNodeRecord(remotePrivateKey, 1L).require
      val withPrivateOne = EthereumNodeRecord
        .fromNode(makeNode(remotePublicKey, new InetSocketAddress("192.168.1.2", 30303)), remotePrivateKey, seq = 2)
        .require
      val answers = Ref.unsafe[IO, List[EthereumNodeRecord]](List(withoutAddress, withPrivateOne))

      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ => _ => answers.modify(rest => rest.tail -> rest.headOption)
      )

      override val test =
        for
          _ <- service.fetchEnr(remotePeer)
          first <- service.getNodes
          _ <- service.fetchEnr(remotePeer)
          second <- service.getNodes
          // The other nodes hear of it.
          named <- service.findNode(remotePeer)(remotePublicKey)
        yield
          first shouldBe Set(remoteNode)
          val listensAt30303 = remoteNode.copy(address = remoteNode.address.copy(tcpPort = Some(30303)))
          second shouldBe Set(listensAt30303)
          named shouldBe Some(List(listensAt30303))
  }

  behavior of "getNode"

  it should "return none for a node that nobody knows" in test {
    new Fixture:
      override val test =
        for node <- service.getNode(localPublicKey)
        yield node shouldBe None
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

  it should "return all nodes which have an ENR" in test {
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
        nodes0 shouldBe empty
        nodes1 shouldBe Set(remoteNode)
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
      yield state.kBuckets.contains(localPeer) shouldBe true
  }

  "The service" should "never bond with, ask, store or name itself, however it hears of itself" in test {
    new Fixture:
      val called = new java.util.concurrent.ConcurrentLinkedQueue[Peer[InetSocketAddress]]
      override lazy val rpc = unimplementedRPC.copy(
        ping = peer => _ => IO(called.add(peer)).as(Some(None)),
        enrRequest = peer => _ => IO(called.add(peer)).as(Option.when(peer == remotePeer)(remoteENR)),
        findNode = peer => _ => IO(called.add(peer)).as(Some(List(localNode, remoteNode)))
      )
      override lazy val config = defaultConfig.copy(knownPeers = Set(localNode, remoteNode))

      override val test = for
        _ <- service.enroll
        _ <- service.addNode(localNode)
        _ <- service.ping(localPeer)(Some(9L))
        looked <- service.lookup(localPublicKey)
        random <- service.getRandomNodes
        nodes <- service.getNodes
        named <- service.findNode(remotePeer)(localPublicKey)
        state <- stateRef.get
      yield
        (called.toArray.toSet should not).contain(localPeer)
        looked.exists(_.id == localPublicKey) shouldBe false
        random.exists(_.id == localPublicKey) shouldBe false
        nodes shouldBe Set(remoteNode)
        named shouldBe Some(List(remoteNode))
        state.nodeMap.keySet shouldBe Set(remotePublicKey)
        state.enrMap.keySet shouldBe Set(remotePublicKey)
  }

  it should "name as many nodes as there is room for in an answer, itself not counted" in test {
    new LookupFixture:
      override val expectedTarget = None
      override val test =
        for
          _ <- randomNodes.traverse { case (node, enr) =>
            stateRef.update(
              _.withEnrAndAddress(Peer(node.id, nodeAddressToInetSocketAddress(node.address)), enr, node.address)
            )
          }
          state <- stateRef.get
        yield
          state.nodeMap.size should be > 3
          state.closestNodes(localNode.kademliaId, 3) should have size 3
  }

  it should "remember who contacted it before it asked them, as long as it knows them" in test {
    new Fixture:
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = _ => _ => IO.pure(None)
      )
      private val caller = Peer(remotePublicKey, new InetSocketAddress("127.0.0.1", 40001))
      private val earlier = Peer(remotePublicKey, new InetSocketAddress("127.0.0.1", 40002))
      override val test = for
        _ <- stateRef.update(_.setEnrolled)
        _ <- service.bond(remotePeer)
        _ <- service.ping(remotePeer)(None)
        // One whose bond has expired is no stranger.
        _ <- stateRef.update(_.withLastPongTimestamp(earlier, 1L))
        _ <- service.ping(earlier)(None)
        _ <- AwaitCondition.until(stateRef.get)(_.lastPongTimestampMap(earlier) > 1L)
        _ <- service.ping(caller)(None)
        _ <- AwaitCondition.until(stateRef.get)(_.lastPongTimestampMap.contains(caller))
        known = List(remotePeer, earlier, caller).map(callers.contains)
        _ = callers.contains(caller.id) shouldBe true
        _ <- service.removePeer(caller)
        after = callers.contains(caller)
      yield
        known shouldBe List(false, false, true)
        after shouldBe false
  }

  behavior of "the memory of the service"

  import DiscoveryService.{MaxBonding, MaxBondingForCaller, MaxBonds, MaxCallers, MaxEnrFetches, MaxNodes}
  import DiscoveryService.{ReservedBonds, ReservedNodes, Shares}

  private val Now = 1000L * 3600 * 24 * 365

  /** The `n`th of many peers, each with its own key and network. */
  private def peerNo(n: Int): Peer[InetSocketAddress] =
    Peer(
      PublicKey(BitVector.fromInt(n).padLeft(512)),
      new InetSocketAddress(
        InetAddress.getByAddress(Array[Byte]((20 + (n >> 16)).toByte, (n >> 8).toByte, n.toByte, 1)),
        30303
      )
    )

  private def addressOf(peer: Peer[InetSocketAddress]) =
    Node.Address(peer.address.getAddress, peer.address.getPort, Some(peer.address.getPort))

  /** With the key of number `n`, at this address. */
  private def peerAt(n: Int, ip: String, port: Int = 30303): Peer[InetSocketAddress] =
    Peer(peerNo(n).id, new InetSocketAddress(ip, port))

  trait MemoryFixture extends Fixture:
    val bootstrap: Peer[InetSocketAddress] = peerNo(3)
    override lazy val config: DiscoveryConfig =
      defaultConfig.copy(knownPeers = Set(Node(bootstrap.id, addressOf(bootstrap))))
    val expired: Long = Now - config.bondExpiration.toMillis

    /** Knows the record of each of these, outside the k-buckets, and has a bond of this time with it. */
    def withNodes(state: State[InetSocketAddress], nodes: Iterable[(Peer[InetSocketAddress], Long)]) =
      nodes.foldLeft(state) { case (s, (peer, bond)) =>
        s.withEnrAndAddress(peer, remoteENR, addressOf(peer), addToBucket = false).withLastPongTimestamp(peer, bond)
      }

    def hasRoomForNode(state: State[InetSocketAddress], peer: Peer[InetSocketAddress], hasPlace: Boolean = false) =
      state.hasRoomForNode(peer, hasPlace, Set(bootstrap))

    def hasRoomForBond(state: State[InetSocketAddress], peer: Peer[InetSocketAddress]) =
      state.hasRoomForBond(peer, Set(bootstrap), nodeAddressToInetSocketAddress)

    def withoutExpired(state: State[InetSocketAddress]) =
      expiredOf(state).foldLeft(state)((s, change) => change(s))

    def expiredOf(state: State[InetSocketAddress]) =
      state.expired(expired, Set(bootstrap), nodeAddressToInetSocketAddress)

    /** Shows the differences only: printing thousands of nodes takes minutes. */
    def checkChange[K](before: Set[K], after: Set[K])(gone: K*)(added: K*) =
      before.diff(after) shouldBe gone.toSet
      after.diff(before) shouldBe added.toSet

    /** Every other map of nodes has those of `nodeMap` only, and the tallies count what is there. */
    def checkMaps(state: State[InetSocketAddress]) =
      checkChange(state.nodeMap.keySet, state.enrMap.keySet)()()
      checkChange(state.nodeMap.keySet, state.kademliaIdToNodeId.values.toSet)()()
      state.elsewhere.keySet.diff(state.nodeMap.keySet) shouldBe empty
      checkChange(state.nodeMap.keySet, state.storedFrom.keySet)()()
      val nodes = state.storedFrom.values.foldLeft(Shares.empty)(_ `add` _)
      val bonds = state.lastPongTimestampMap.keys.foldLeft(Shares.empty)((t, peer) => t.add(peer.address.getAddress))
      (state.nodeTally == nodes) shouldBe true
      (state.bondTally == bonds) shouldBe true

  /** Runs a service for as long as `test`, which gets its stats and what handles the packets. Lookups end at once as
    * long as `lookupsEnd`.
    */
  private def whileRunning(lookupsEnd: => Boolean = true)(
      test: (DiscoveryStats, DiscoveryRPC[Peer[InetSocketAddress]]) => IO[Assertion]
  ): Assertion =
    val (publicKey, privateKey) = sigalg.newKeyPair
    val stats = new DiscoveryStats
    var handler: DiscoveryRPC[Peer[InetSocketAddress]] = null
    val network = new DiscoveryNetwork[InetSocketAddress]:
      override def startHandling(h: DiscoveryRPC[Peer[InetSocketAddress]]) = IO { handler = h } >> Deferred[IO, Unit]
      override val ping = _ => _ => IO.pure(Some(None))
      override val findNode = _ => _ => IO(lookupsEnd).ifM(IO.pure(Some(Nil)), IO.never)
      override val enrRequest = _ => _ => IO.pure(None)
    def node(peer: Peer[InetSocketAddress]) = Node(peer.id, addressOf(peer))
    val program = DiscoveryService[InetSocketAddress](
      publicKey,
      () => EthereumNodeRecord.fromNode(node(peerNo(0)).copy(id = publicKey), privateKey, seq = 1).require,
      defaultConfig.copy(discoveryPeriod = 1.minute, knownPeers = Set(node(peerNo(1)))),
      network,
      nodeAddressToInetSocketAddress,
      stats = stats
    ).surround(IO.defer(test(stats, handler)))
    TestControl.executeEmbed(program).unsafeRunSync()

  it should "forget a bond once it has expired, without a further contact" in whileRunning() { (stats, handler) =>
    def bonds = IO(stats.table.remembered("bonds"))
    for
      // The bootstrap node, from another address than the one we know.
      _ <- handler.ping(Peer(peerNo(1).id, peerNo(0).address))(None)
      _ <- (2 to 11).toList.traverse_(n => handler.ping(peerNo(n))(None))
      _ <- IO.sleep(defaultConfig.bondExpiration - 1.minute)
      before <- bonds
      now <- IO.realTime
      oldest = stats.oldestBondSeconds(now.toMillis)
      // It is computed when it is read.
      later = stats.oldestBondSeconds(now.toMillis + 5000)
      _ <- IO.sleep(3.minutes)
      after <- bonds
    yield
      before shouldBe 12
      oldest should ((be > 43000L).and(be < 43200L))
      later shouldBe oldest + 5
      after shouldBe 1
      stats.table.bootnodesAnswered shouldBe 1
      // The bond of the bootstrap node is left out.
      stats.oldestBondSeconds() shouldBe 0
  }

  it should "forget a bond while a lookup does not end" in {
    var lookupsEnd = true
    whileRunning(lookupsEnd) { (stats, handler) =>
      for
        _ <- handler.ping(peerNo(2))(None)
        _ <- IO { lookupsEnd = false }
        _ <- IO.sleep(defaultConfig.bondExpiration - 1.minute)
        now <- IO.realTime
        oldest = stats.oldestBondSeconds(now.toMillis)
        _ <- IO.sleep(3.minutes)
      yield
        oldest should be > 43000L
        stats.oldestBondSeconds() shouldBe 0
    }
  }

  it should "forget the expired bond of a node it has a record of, and still know that it has asked it" in test {
    new MemoryFixture:
      override lazy val rpc =
        unimplementedRPC.copy(ping = _ => _ => IO.pure(Some(None)), enrRequest = _ => _ => IO.none)
      private val (atRecord, moved, bonded, stranger) = (peerNo(1), peerNo(2), peerNo(4), peerNo(5))
      private val movedTo = Peer(moved.id, new InetSocketAddress("82.1.1.1", 30303))
      private val bondedElsewhere = Peer(bonded.id, new InetSocketAddress("82.1.1.2", 30303))
      override val test = for
        now <- service.currentTimeMillis
        old = now - config.bondExpiration.toMillis - 1000
        _ <- stateRef.update(empty =>
          withNodes(empty.setEnrolled, List(atRecord -> old, moved -> old, bonded -> now))
            .withLastPongTimestamp(movedTo, old)
            .withLastPongTimestamp(bondedElsewhere, now)
            .copy(elsewhere = List(movedTo, bondedElsewhere).map(peer => peer.id -> peer.address.getAddress).toMap)
        )
        _ <- service.forgetExpired
        state <- stateRef.get
        _ <- List(atRecord, moved, stranger).traverse_(service.bondWithCaller)
      yield
        state.lastPongTimestampMap.keySet shouldBe Set(bonded, bondedElsewhere)
        state.elsewhere.keySet shouldBe Set(bonded.id)
        List(atRecord, moved, stranger).filter(callers.contains) shouldBe List(stranger)
  }

  it should "have no more than the most bonds, and forget the oldest ones to make room" in test {
    new MemoryFixture:
      private val most = MaxBonds - ReservedBonds
      // One in the k-buckets, one of which it only has the record, and one of which it knows nothing.
      private val (placed, recorded, newcomer) = (peerNo(1), peerNo(2), peerNo(MaxBonds + 1))
      override val test = for
        now <- service.currentTimeMillis
        // The first ones are the oldest.
        _ <- stateRef.update { empty =>
          (1 to most)
            .foldLeft(empty)((s, n) => s.withLastPongTimestamp(peerNo(n), now - MaxBonds + n))
            .withEnrAndAddress(placed, remoteENR, addressOf(placed))
            .withEnrAndAddress(recorded, remoteENR, addressOf(recorded), addToBucket = false)
        }
        full <- stateRef.get
        _ <- service.updateLastPongTime(newcomer)
        refused <- stateRef.get
        _ <- service.updateLastPongTime(peerNo(most))
        renewed <- stateRef.get
        _ <- service.forgetExpired
        swept <- stateRef.get
        _ <- service.updateLastPongTime(newcomer)
        after <- stateRef.get
      yield
        (refused == full) shouldBe true
        stats.rejected(RejectReason.BondLimit) shouldBe 1
        renewed.lastPongTimestampMap(peerNo(most)) should be >= now
        val gone = 2 +: (4 to MaxBonds / 8 + 2)
        checkChange(full.lastPongTimestampMap.keySet, swept.lastPongTimestampMap.keySet)(gone.map(peerNo)*)()
        checkMaps(swept)
        after.lastPongTimestampMap.contains(newcomer) shouldBe true

        // Bootstrap nodes and those in the k-buckets have places of their own, up to the hard limit.
        val without =
          full.clearLastPongTimestamp(placed).clearLastPongTimestamp(recorded).clearLastPongTimestamp(bootstrap)
        val others = (1 to 3).foldLeft(without)((s, n) => s.withLastPongTimestamp(peerNo(most + n), now))
        List(placed, bootstrap, recorded).map(hasRoomForBond(others, _)) shouldBe List(true, true, false)
        val hard = (most + 4 to MaxBonds + 3).foldLeft(others)((s, n) => s.withLastPongTimestamp(peerNo(n), now))
        hard.lastPongTimestampMap.size shouldBe MaxBonds
        List(placed, bootstrap, peerNo(most)).map(hasRoomForBond(hard, _)) shouldBe List(false, false, true)
  }

  it should "have no more than the most nodes, and forget those without a bond to make room" in test {
    new MemoryFixture:
      private val most = MaxNodes - ReservedNodes
      private val newcomer = peerNo(MaxNodes + 1)
      override val test = stateRef.get.map { empty =>
        val full = withNodes(empty, (1 to most).map(n => peerNo(n) -> Now))
        // All of them have answered lately, so they stay.
        hasRoomForNode(full, newcomer) shouldBe false
        hasRoomForNode(full, newcomer, hasPlace = true) shouldBe true
        hasRoomForNode(full, peerNo(7)) shouldBe true
        checkChange(full.nodeMap.keySet, withoutExpired(full).nodeMap.keySet)()()

        // Expired: a bootstrap node, one in the k-buckets, one that has answered elsewhere since, and two others.
        val ip = InetAddress.getByName("82.1.1.1")
        val old = List(3, 4, 5, 8, 9)
          .foldLeft(full)((s, n) => s.withLastPongTimestamp(peerNo(n), expired))
          .withLastPongTimestamp(Peer(peerNo(5).id, new InetSocketAddress(ip, 30303)), Now)
        val state = old.copy(
          kBuckets = old.kBuckets.add(peerNo(4)),
          elsewhere = Map(peerNo(5).id -> ip, peerNo(9).id -> ip)
        )
        val swept = withoutExpired(state)
        checkChange(state.nodeMap.keySet, swept.nodeMap.keySet)(peerNo(8).id, peerNo(9).id)()
        checkMaps(swept)
        hasRoomForNode(swept, newcomer) shouldBe true

        // With room for more, the record of a node outlives the bond.
        val some = withNodes(empty, List(peerNo(8) -> expired))
        withoutExpired(some).nodeMap.keySet shouldBe Set(peerNo(8).id)

        val hard = withNodes(full, (most + 1 to MaxNodes).map(n => peerNo(n) -> Now))
        hasRoomForNode(hard, newcomer, hasPlace = true) shouldBe false
        hasRoomForNode(hard, peerNo(7)) shouldBe true
      }
  }

  it should "store no record without room for it" in test {
    new MemoryFixture:
      private val newcomer = peerAt(MaxNodes + 1, "20.0.1.200")
      override val test = for
        now <- service.currentTimeMillis
        // Its network has as many nodes in the k-buckets as it may have.
        limits = SubnetLimits(prefixLength = 24, forBucket = 1, forTable = 1)
        _ <- stateRef.update { _ =>
          withNodes(State(localPublicKey, limits), (2 to MaxNodes - ReservedNodes).map(n => peerNo(n) -> now))
            .withEnrAndAddress(peerNo(1), remoteENR, addressOf(peerNo(1)))
            .withLastPongTimestamp(peerNo(1), now)
        }
        full <- stateRef.get
        stored <- service.storePeer(newcomer, remoteENR, addressOf(newcomer))
        state <- stateRef.get
        // Now one can go.
        _ <- stateRef.update(_.withLastPongTimestamp(peerNo(2), 1L))
        _ <- service.forgetExpired
        storedThen <- service.storePeer(newcomer, remoteENR, addressOf(newcomer))
        after <- stateRef.get
      yield
        stored shouldBe None
        (state == full) shouldBe true
        stats.rejected(RejectReason.RecordLimit) shouldBe 1
        storedThen shouldBe Some(remoteENR)
        checkChange(full.nodeMap.keySet, after.nodeMap.keySet)(peerNo(2).id)(newcomer.id)
        checkMaps(after)
  }

  it should "bond with no more peers and fetch no more records at the same time than it may" in test {
    new MemoryFixture:
      val pinged = new AtomicInteger(0)
      override lazy val rpc = unimplementedRPC.copy(ping = _ => _ => IO(pinged.incrementAndGet()) >> IO.never)
      private def bondingWith(count: Int) =
        IO(pinged.set(0)) >> stateRef.update(
          _.copy(bondingResultsMap =
            (1 to count).map(n => peerNo(1000 + n) -> DiscoveryService.BondingResults.unsafe()).toMap
          )
        )
      // As many as there is room for wait for an answer. The others end at once.
      private def refused(count: Int, bond: Peer[InetSocketAddress] => IO[Unit]) =
        for
          ended <- IO.ref(0)
          fibers <- (10 until 10 + count).toList.parTraverse(n => (bond(peerNo(n)) >> ended.update(_ + 1)).start)
          _ <- AwaitCondition.until((ended.get, IO(pinged.get)).mapN(_ + _))(_ >= count)
          result <- ended.get
          _ <- fibers.traverse_(_.cancel)
        yield result
      override val test = for
        _ <- bondingWith(MaxBonding - 3)
        asked <- refused(50, service.bond(_).void)
        _ <- bondingWith(MaxBondingForCaller - 3)
        callers <- refused(50, service.bondWithCaller)
        _ <- stateRef.update(
          _.copy(fetchEnrMap =
            (1 to MaxEnrFetches).map(peerNo(_) -> Deferred.unsafe[IO, Option[EthereumNodeRecord]]).toMap
          )
        )
        fetched <- service.fetchEnr(remotePeer)
      yield
        asked shouldBe 47
        callers shouldBe 47
        stats.rejected(RejectReason.BondingLimit) shouldBe 94
        fetched shouldBe None
  }

  it should "remember no more than the most callers, and bond with no other until there is room" in test {
    new MemoryFixture:
      val pinged = new AtomicInteger(0)
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO(pinged.incrementAndGet()).as(Some(None)),
        enrRequest = _ => _ => IO.none
      )
      private val (bonded, recorded, newcomer) = (peerNo(1), peerNo(2), peerNo(MaxCallers + 1))
      override val test = for
        now <- service.currentTimeMillis
        _ <- stateRef.update(
          _.withLastPongTimestamp(bonded, now).withEnrAndAddress(recorded, remoteENR, addressOf(recorded))
        )
        added = (1 to MaxCallers).forall(n => callers.add(peerNo(n)))
        again = callers.add(bonded)
        refused = callers.add(newcomer)
        size = callers.size
        _ <- service.bondWithCaller(newcomer)
        asked = pinged.get
        _ <- service.forgetExpired
        left = callers.size
        _ <- service.bondWithCaller(newcomer)
      yield
        added shouldBe true
        again shouldBe true
        refused shouldBe false
        size shouldBe MaxCallers
        asked shouldBe 0
        left shouldBe 2
        pinged.get shouldBe 1
        List(bonded, recorded, newcomer).filterNot(callers.contains) shouldBe empty
  }

  trait SharesFixture extends MemoryFixture:
    override lazy val rpc = unimplementedRPC.copy(
      ping = _ => _ => IO.pure(Some(None)),
      enrRequest = _ => _ => IO.none
    )

    /** How many of these it has bonded with and answers, after each has contacted it. */
    def answered(peers: Seq[Peer[InetSocketAddress]]): IO[Int] =
      peers.toList.parTraverse_(service.bondWithCaller) >>
        peers.toList.traverse(service.findNode(_)(localPublicKey)).map(_.count(_.isDefined))

  it should "bond with some of one address and of one network, and with others beside them" in test {
    new SharesFixture:
      private val ofAddress = (101 to 120).map(n => peerAt(n, "82.1.1.1", n))
      private val ofNetwork = (201 to 220).map(n => peerAt(n, s"82.1.1.$n"))
      private val hosts6 = (301 to 320).map(n => peerAt(n, s"2a01:4f8:1:1::$n"))
      private val networks6 = (401 to 420).map(n => peerAt(n, s"2a01:4f8:1:$n::1"))
      override val test = for
        address <- answered(ofAddress)
        network <- answered(ofNetwork)
        other <- answered(List(peerAt(1, "82.1.2.1")))
        address6 <- answered(hosts6)
        network6 <- answered(networks6)
        other6 <- answered(List(peerAt(2, "2a01:4f8:2:1::1")))
        state <- stateRef.get
      yield
        List(address, network, other) shouldBe List(5, 5, 1)
        List(address6, network6, other6) shouldBe List(5, 5, 1)
        stats.rejected(RejectReason.CallerLimit) shouldBe 60
        callers.size shouldBe 22
        checkMaps(state)

        // A bootstrap node has a place all the same, and so has a node in the k-buckets.
        val crowded =
          (1 to 10).foldLeft(state)((s, n) => s.withLastPongTimestamp(peerAt(500 + n, s"20.0.3.${n + 1}"), 1L))
        hasRoomForBond(crowded, peerAt(600, "20.0.3.100")) shouldBe false
        hasRoomForBond(crowded, bootstrap) shouldBe true
        val node = peerAt(601, "20.0.3.101")
        hasRoomForBond(crowded.withEnrAndAddress(node, remoteENR, addressOf(node)), node) shouldBe true
  }

  it should "count a node at the address it answers from, not at the one in its record" in test {
    new MemoryFixture:
      private val records = new java.util.concurrent.ConcurrentHashMap[PublicKey, EthereumNodeRecord]

      /** Answers from `ip` with a record that names `named`. */
      private def nodeAt(ip: String, named: String) =
        val (id, key) = sigalg.newKeyPair
        val address = Node.Address(InetAddress.getByName(named), 30303, Some(30303))
        records.put(id, EthereumNodeRecord.fromNode(Node(id, address), key, seq = 1).require)
        Peer(id, new InetSocketAddress(ip, 30303))
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => _ => IO.pure(Some(None)),
        enrRequest = peer => _ => IO(Some(records.get(peer.id)))
      )
      private def stored(peers: Seq[Peer[InetSocketAddress]]) =
        peers.toList.traverse(peer => service.fetchEnr(peer) >> service.isBonded(peer)) >>
          stateRef.get.map(state => peers.count(peer => state.nodeMap.contains(peer.id)))
      override val test = for
        // One node of a network can have a place in the k-buckets.
        _ <- stateRef.set(State(localPublicKey, SubnetLimits(prefixLength = 24, forBucket = 1, forTable = 1)))
        named <- stored((1 to 12).map(n => nodeAt(s"82.1.1.$n", s"82.2.2.$n")))
        honest = (101 to 103).map(n => nodeAt(s"82.2.2.$n", s"82.2.2.$n"))
        there <- stored(honest)
        bonded <- honest.toList.traverse(service.isBonded)
        state <- stateRef.get
        // One of them answers from another network now.
        moved = Peer(honest.last.id, new InetSocketAddress("82.3.3.3", 30303))
        _ <- service.fetchEnr(moved)
        after <- stateRef.get
      yield
        named shouldBe 10
        there shouldBe 3
        bonded shouldBe List(true, true, true)
        checkMaps(state)
        after.storedFrom(moved.id) shouldBe moved.address.getAddress
        checkMaps(after)
  }

  it should "bond with all nodes of the local network, on one address or many" in test {
    new SharesFixture:
      private val peers = (101 to 150).flatMap(n =>
        List(peerAt(n, "127.0.0.1", n), peerAt(200 + n, "10.0.0.2", n), peerAt(400 + n, s"192.168.1.$n"))
      )
      override val test = for
        bonded <- answered(peers)
        _ <- peers.toList.traverse_(peer => service.storePeer(peer, remoteENR, addressOf(peer)))
        state <- stateRef.get
      yield
        bonded shouldBe 150
        state.nodeMap.size shouldBe 150
  }

  it should "make room for a new caller, bond or record of a network once others have expired" in test {
    new SharesFixture:
      private def peers(numbers: Range) = numbers.map(n => peerAt(n, s"82.1.1.$n"))
      override val test = for
        now <- service.currentTimeMillis
        _ <- stateRef.update { _ =>
          val limits = SubnetLimits(prefixLength = 24, forBucket = 1, forTable = 1)
          withNodes(State(localPublicKey, limits), peers(101 to 110).map(_ -> now))
        }
        _ = peers(101 to 110).foreach(callers.add(_))
        newcomer = peerAt(120, "82.1.1.120")
        // It could have the one place in the k-buckets.
        _ <- stateRef.update(
          _.withEnrAndAddress(peerAt(100, "82.1.1.100"), remoteENR, addressOf(peerAt(100, "82.1.1.100")))
        )
        _ <- service.forgetExpired
        before <- answered(List(newcomer))
        stored <- service.storePeer(newcomer, remoteENR, addressOf(newcomer))
        _ <- stateRef.update(s => peers(101 to 104).foldLeft(s)(_.withLastPongTimestamp(_, 1L)))
        _ <- service.forgetExpired
        after <- answered(List(newcomer))
        storedThen <- service.storePeer(newcomer, remoteENR, addressOf(newcomer))
        state <- stateRef.get
      yield
        (before, stored) shouldBe (0, None)
        (after, storedThen) shouldBe (1, Some(remoteENR))
        peers(101 to 104).filter(callers.contains) shouldBe empty
        state.nodeMap.keySet shouldBe (peers(105 to 110).map(_.id).toSet + newcomer.id + peerNo(100).id)
        checkMaps(state)
  }

  it should "keep what was renewed while it forgets what has expired" in test {
    new MemoryFixture:
      private val (renewed, silent) = (peerAt(1, "82.1.1.1"), peerAt(2, "82.1.1.2"))
      private val others = (11 to 20).map(n => peerAt(n, s"82.1.1.$n"))
      private val movedTo = InetAddress.getByName("82.2.1.1")
      override val test = stateRef.get.map { empty =>
        val state = withNodes(empty, (others :+ renewed :+ silent).map(_ -> expired))
          .copy(elsewhere = Map(renewed.id -> movedTo, silent.id -> movedTo))
        val changes = expiredOf(state)
        val after = changes.foldLeft(state.withLastPongTimestamp(renewed, Now))((s, change) => change(s))
        after.nodeMap.keySet shouldBe Set(renewed.id)
        after.lastPongTimestampMap.keySet shouldBe Set(renewed)
        after.elsewhere.keySet shouldBe Set(renewed.id)
        checkMaps(after)
      }
  }

  it should "count the bonds and nodes of each network right after any change" in test {
    new MemoryFixture:
      private val random = new Random(7)
      private def peer() = peerAt(1 + random.nextInt(30), s"82.1.${random.nextInt(3)}.${1 + random.nextInt(4)}")
      private def change(state: State[InetSocketAddress]) =
        val one = peer()
        random.nextInt(7) match
          case 0 | 1 => state.withLastPongTimestamp(one, if random.nextBoolean() then Now else expired)
          // The record can name another address than the one it comes from.
          case 2 | 3 => state.withEnrAndAddress(one, remoteENR, addressOf(peer()), addToBucket = random.nextBoolean())
          case 4     => state.clearLastPongTimestamp(one)
          case 5 =>
            if random.nextBoolean() then state.removePeer(one, nodeAddressToInetSocketAddress)
            else state.removePeer(one.id, nodeAddressToInetSocketAddress)
          case _ => if random.nextInt(5) == 0 then withoutExpired(state) else state
      override val test = stateRef.get.map { empty =>
        val states = Iterator.iterate(empty)(change).take(2000).toList
        states.foreach(checkMaps)
        states.exists(_.nodeMap.size > 9) shouldBe true
      }
  }

  behavior of "announce"

  it should "ping the nodes we are bonded with, with the number our record has now" in test {
    new Fixture:
      val pinged = new java.util.concurrent.atomic.AtomicReference[Option[Long]](None)
      override lazy val rpc = unimplementedRPC.copy(
        ping = _ => seq => IO(pinged.set(seq)).as(Some(None))
      )
      val renewed = EthereumNodeRecord.fromNode(localNode, localPrivateKey, seq = 2).require

      override val test = for
        // Seed a pong timestamp a second in the past: the ping stores the current millisecond, which can equal
        // a `time0` read in the same millisecond, and then `> time0` would never hold.
        time0 <- service.currentTimeMillis.map(_ - 1000)
        _ <- stateRef.update(_.withLastPongTimestamp(remotePeer, time0))
        _ <- IO(ownRecord.set(renewed))
        _ <- service.announce
        // The pings run in the background; wait until the new Pong timestamp lands.
        _ <- AwaitCondition.until(stateRef.get)(_.lastPongTimestampMap(remotePeer) > time0)
        served <- service.enrRequest(remotePeer)(())
      yield
        pinged.get shouldBe Some(2L)
        served shouldBe Some(renewed)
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

    lazy val ownRecord = new java.util.concurrent.atomic.AtomicReference(localENR)

    lazy val stateRef = Ref.unsafe[IO, DiscoveryService.State[InetSocketAddress]](
      DiscoveryService.State[InetSocketAddress](localPublicKey, SubnetLimits.fromConfig(config))
    )

    lazy val config: DiscoveryConfig = defaultConfig

    lazy val rpc = unimplementedRPC

    lazy val tags: List[KeyValueTag] = Nil

    lazy val stats = new DiscoveryStats

    lazy val callers = new DiscoveryService.Callers[InetSocketAddress]

    // Only using `new` for testing, normally we'd use it as a Resource with `apply`.
    lazy val service = new DiscoveryService.ServiceImpl[InetSocketAddress](
      () => ownRecord.get,
      config,
      rpc,
      stateRef,
      toAddress = nodeAddressToInetSocketAddress,
      enrFilter = KeyValueTag.toFilter(tags),
      stats = stats,
      callers = callers
    )

  def nodeAddressToInetSocketAddress(address: Node.Address): InetSocketAddress =
    new InetSocketAddress(address.ip, address.udpPort)
