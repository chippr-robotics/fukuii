package com.chipprbots.ethereum.network.discovery

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ManualTime
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.Resource
import cats.effect.unsafe.IORuntime

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import scala.util.control.NoStackTrace

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import com.chipprbots.scalanet.discovery.crypto.PublicKey
import com.chipprbots.scalanet.discovery.ethereum.DiscoveryStats
import com.chipprbots.scalanet.discovery.ethereum.EthereumNodeRecord
import com.chipprbots.scalanet.discovery.ethereum.Node as ENode
import com.chipprbots.scalanet.discovery.ethereum.v4.DiscoveryService
import com.chipprbots.scalanet.discovery.ethereum.v5
import org.scalamock.scalatest.MockFactory
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers
import scodec.bits.BitVector

import com.chipprbots.ethereum.LongPatience
import com.chipprbots.ethereum.db.storage.KnownNodesStorage
import com.chipprbots.ethereum.testing.LogCapture
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config

class PeerDiscoveryManagerSpec extends AnyFlatSpecLike with Matchers with Eventually with MockFactory with LongPatience:

  given runtime: IORuntime = IORuntime.global

  val defaultConfig: DiscoveryConfig = DiscoveryConfig(Config.config, bootstrapNodes = Set.empty)

  val sampleKnownUris: Set[URI] = Set(
    "enode://a59e33ccd2b3e52d578f1fbd70c6f9babda2650f0760d6ff3b37742fdcdfdb3defba5d56d315b40c46b70198c7621e63ffa3f987389c7118634b0fefbbdfa7fd@51.158.191.43:38556?discport=38556",
    "enode://651b484b652c07c72adebfaaf8bc2bd95b420b16952ef3de76a9c00ef63f07cca02a20bd2363426f9e6fe372cef96a42b0fec3c747d118f79fd5e02f2a4ebd4e@51.158.190.99:45678?discport=45678",
    "enode://9b1bf9613d859ac2071d88509ab40a111b75c1cfc51f4ad78a1fdbb429ff2405de0dc5ea8ae75e6ac88e03e51a465f0b27b517e78517f7220ae163a2e0692991@51.158.190.99:30426?discport=30426"
  ).map(new java.net.URI(_))

  val sampleNodes: Set[Node] = Set(
    "enode://111bd28d5b2c1378d748383fd83ff59572967c317c3063a9f475a26ad3f1517642a164338fb5268d4e32ea1cc48e663bd627dec572f1d201c7198518e5a506b1@88.99.216.30:45834?discport=45834",
    "enode://2b69a3926f36a7748c9021c34050be5e0b64346225e477fe7377070f6289bd363b2be73a06010fd516e6ea3ee90778dd0399bc007bb1281923a79374f842675a@51.15.116.226:30303?discport=30303"
  ).map(new java.net.URI(_)).map(Node.fromUri)

  /** Upper bound for a reply that is expected: it returns when the reply arrives, so only a bug waits this long. */
  private val Guard: FiniteDuration = 60.seconds

  trait Fixture:
    lazy val testKit: ActorTestKit = ActorTestKit()
    lazy val status: DiscoveryStatus = DiscoveryStatus()
    lazy val discoveryConfig: DiscoveryConfig = defaultConfig
    lazy val knownNodesStorage: KnownNodesStorage = mock[KnownNodesStorage]
    lazy val discoveryService: DiscoveryService = mock[DiscoveryService]
    lazy val discoveryServiceResource: Resource[IO, NodeSource] =
      Resource.pure[IO, NodeSource](NodeSource.discv4(discoveryService))

    // Never reached unless the config has DNS domains; the tests that give it some replace it with an in-memory tree.
    lazy val dnsLookup: DnsDiscovery.TxtLookup = DnsDiscovery.JndiTxtLookup

    lazy val peerDiscoveryManager: ActorRef[PeerDiscoveryManager.Command] =
      testKit.spawn(
        PeerDiscoveryManager(
          localNodeId = org.apache.pekko.util.ByteString.fromString("test-node"),
          discoveryConfig = discoveryConfig,
          knownNodesStorage = knownNodesStorage,
          discoveryServiceResource = discoveryServiceResource,
          dnsLookup = dnsLookup,
          status = status
        )(using nodeRuntime)
      )

    lazy val nodeRuntime: IORuntime = runtime

    /** Send GetDiscoveredNodesInfoReq and wait for the response. */
    def getPeers(timeout: FiniteDuration = 3.seconds): PeerDiscoveryManager.DiscoveredNodesInfo =
      val probe = testKit.createTestProbe[PeerDiscoveryManager.DiscoveredNodesInfo]()
      peerDiscoveryManager ! PeerDiscoveryManager.GetDiscoveredNodesInfoReq(probe.ref)
      probe.receiveMessage(timeout)

    /** Send GetRandomNodeInfoReq and wait for the response. Throws on timeout. */
    def getRandomPeer(timeout: FiniteDuration = 8.seconds): PeerDiscoveryManager.RandomNodeInfo =
      val probe = testKit.createTestProbe[PeerDiscoveryManager.RandomNodeInfo]()
      peerDiscoveryManager ! PeerDiscoveryManager.GetRandomNodeInfoReq(probe.ref)
      probe.receiveMessage(timeout)

    /** Send GetRandomNodeInfoReq and assert no response arrives within `timeout`. */
    def expectNoRandomPeer(timeout: FiniteDuration = 500.millis): Unit =
      val probe = testKit.createTestProbe[PeerDiscoveryManager.RandomNodeInfo]()
      peerDiscoveryManager ! PeerDiscoveryManager.GetRandomNodeInfoReq(probe.ref)
      probe.expectNoMessage(timeout)

    // Asked for the sequence numbers of the nodes.
    discoveryService.getRecord.expects(*).returning(IO.none).anyNumberOfTimes()

    def test(): Unit

  def test(fixture: Fixture): Unit =
    try fixture.test()
    finally fixture.testKit.shutdownTestKit()

  def toENode(node: Node): ENode =
    ENode(
      id = PublicKey(BitVector(node.id.toArray[Byte])),
      address = ENode.Address(ip = node.addr, udpPort = node.udpPort, tcpPort = node.tcpPort)
    )

  behavior.of("PeerDiscoveryManager")

  it should "serve no peers if discovery is disabled and known peers are disabled and the manager isn't started" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new Fixture:
      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = false, reuseKnownNodes = false)

      override def test(): Unit =
        getPeers().nodes shouldBe empty
  }

  it should "serve the bootstrap nodes if known peers are reused even discovery isn't enabled and the manager isn't started" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new Fixture:
      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = false, reuseKnownNodes = true, bootstrapNodes = sampleNodes)

      override def test(): Unit =
        getPeers().nodes should contain theSameElementsAs sampleNodes
  }

  it should "serve the known peers if discovery is enabled and the manager isn't started" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new Fixture:
      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = true)

      (() => knownNodesStorage.getKnownNodes)
        .expects()
        .returning(sampleKnownUris)
        .once()

      override def test(): Unit =
        getPeers().nodes.map(_.toUri) should contain theSameElementsAs sampleKnownUris
  }

  it should "merge the known peers with the service if it's started" taggedAs (UnitTest, NetworkTest) in test {
    new Fixture:
      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = true)

      (() => knownNodesStorage.getKnownNodes)
        .expects()
        .returning(sampleKnownUris)
        .once()

      // getRandomNodes is wrapped in IO.defer in the manager (PR #1090) so the
      // mock is only invoked when the random-node stream is pulled. This test
      // only exercises GetDiscoveredNodesInfo (which uses getNodes), so allow
      // any call count including zero.
      (() => discoveryService.getRandomNodes)
        .expects()
        .returning(IO(sampleNodes.map(toENode).toSet))
        .anyNumberOfTimes()

      (() => discoveryService.getNodes)
        .expects()
        .returning(IO(sampleNodes.map(toENode)))
        .atLeastOnce()

      val expected: Set[URI] = sampleKnownUris ++ sampleNodes.map(_.toUri)

      override def test(): Unit =
        peerDiscoveryManager ! PeerDiscoveryManager.Start
        eventually {
          getPeers().nodes.map(_.toUri) should contain theSameElementsAs expected
        }
  }

  it should "keep serving the known peers if the service fails to start" taggedAs (UnitTest, NetworkTest) in test {
    new Fixture:
      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = true)

      @volatile var started = false

      override lazy val discoveryServiceResource: Resource[IO, NodeSource] =
        Resource.eval {
          IO { started = true } >>
            IO.raiseError[NodeSource](new RuntimeException("Oh no!") with NoStackTrace)
        }

      (() => knownNodesStorage.getKnownNodes)
        .expects()
        .returning(sampleKnownUris)
        .once()

      override def test(): Unit =
        peerDiscoveryManager ! PeerDiscoveryManager.Start
        eventually {
          started shouldBe true
        }
        getPeers().nodes should have size sampleKnownUris.size
  }

  it should "stop using the service after it is stopped" taggedAs (UnitTest, NetworkTest) in test {
    new Fixture:
      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = true)

      (() => knownNodesStorage.getKnownNodes)
        .expects()
        .returning(sampleKnownUris)
        .once()

      // getRandomNodes is wrapped in IO.defer in the manager (PR #1090) so the
      // mock is only invoked when the random-node stream is pulled. This test
      // only exercises GetDiscoveredNodesInfo (which uses getNodes), so allow
      // any call count including zero.
      (() => discoveryService.getRandomNodes)
        .expects()
        .returning(IO(sampleNodes.map(toENode).toSet))
        .anyNumberOfTimes()

      (() => discoveryService.getNodes)
        .expects()
        .returning(IO(sampleNodes.map(toENode)))
        .atLeastOnce()

      override def test(): Unit =
        peerDiscoveryManager ! PeerDiscoveryManager.Start
        eventually {
          getPeers().nodes should have size (sampleKnownUris.size + sampleNodes.size)
        }
        peerDiscoveryManager ! PeerDiscoveryManager.Stop
        eventually {
          getPeers().nodes should have size sampleKnownUris.size
        }
  }

  it should "log errors from the service rather than propagating them to callers" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new Fixture:
      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = false)

      // getRandomNodes is wrapped in IO.defer in the manager (PR #1090) so the
      // mock is only invoked when the random-node stream is pulled. This test
      // only exercises GetDiscoveredNodesInfo (which uses getNodes), so allow
      // any call count including zero.
      (() => discoveryService.getRandomNodes)
        .expects()
        .returning(IO.raiseError(new RuntimeException("Oh no!") with NoStackTrace))
        .anyNumberOfTimes()

      (() => discoveryService.getNodes)
        .expects()
        .returning(IO.raiseError(new RuntimeException("Oh no!") with NoStackTrace))
        .atLeastOnce()

      override def test(): Unit =
        peerDiscoveryManager ! PeerDiscoveryManager.Start
        // In Typed, IO errors are logged rather than forwarded as Status.Failure.
        // The actor stays alive and the caller simply receives no response for that request.
        eventually {
          val probe = testKit.createTestProbe[PeerDiscoveryManager.DiscoveredNodesInfo]()
          peerDiscoveryManager ! PeerDiscoveryManager.GetDiscoveredNodesInfoReq(probe.ref)
          probe.expectNoMessage(500.millis)
        }
  }

  it should "do lookups in the background as it's asked for random nodes" taggedAs (UnitTest, NetworkTest) in test {
    new Fixture:
      // Three distinct candidates from ONE lookup. The feeder pauses RandomNodeFeeder.MinDelay (2 s, real time) between
      // lookups, so a test that needs a second lookup to produce its third node depends on that pause and on how
      // slowly a coverage-instrumented JVM gets there. The queue holds one node: the feeder blocks offering the rest
      // until each is taken.
      val randomNodes: Set[Node] = sampleKnownUris.map(uri => Node.fromUri(uri))
      val lookupCount = new AtomicInteger(0)
      val getNodesCount = new AtomicInteger(0)

      (() => discoveryService.getRandomNodes)
        .expects()
        .returning(IO { lookupCount.incrementAndGet(); randomNodes.map(toENode) })
        .atLeastOnce()

      // Answered only once the manager is in its `started` state; see awaitStarted.
      (() => discoveryService.getNodes)
        .expects()
        .returning(IO { getNodesCount.incrementAndGet(); Set.empty[ENode] })
        .anyNumberOfTimes()

      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = false)

      /** GetRandomNodeInfoReq is dropped without a reply until the manager has finished starting ("caller retries on
        * next tick"), so sending it right after Start races the start-up. A request that is dropped leaves its caller
        * waiting for nothing, and one that is merely slow stays queued and swallows a node meant for the next caller.
        * GetDiscoveredNodesInfoReq is always answered, and in `started` it asks the service for `getNodes`: ask until
        * it has, and the start-up is over.
        */
      def awaitStarted(): Unit =
        val deadline = System.nanoTime() + Guard.toNanos
        while getNodesCount.get() == 0 do
          if System.nanoTime() > deadline then fail(s"The manager did not reach started within $Guard")
          getPeers(Guard)

      override def test(): Unit =
        peerDiscoveryManager ! PeerDiscoveryManager.Start
        awaitStarted()

        // One request per candidate and no retry: every reply is awaited, the bound only turns a bug into a failure.
        val received = (1 to randomNodes.size).map(_ => getRandomPeer(Guard).node).toSet

        received shouldBe randomNodes
        lookupCount.get() should be >= 1
  }

  it should "have no limits per address for static and trusted peers" taggedAs (UnitTest, NetworkTest) in test {
    new Fixture:
      val neighbours: Set[Node] = (1 to 5)
        .map(n => Node(ByteString(Array.fill[Byte](64)(n.toByte)), InetAddress.getByName("5.6.7.8"), 30303, 30303))
        .toSet
      (() => discoveryService.getRandomNodes).expects().returning(IO(neighbours.map(toENode))).anyNumberOfTimes()
      (() => discoveryService.getNodes).expects().returning(IO(neighbours.map(toENode))).anyNumberOfTimes()

      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = false)

      override def test(): Unit =
        // Before discovery runs, as with the static nodes at the start.
        peerDiscoveryManager ! PeerDiscoveryManager.OperatorPeers(neighbours.map(_.id))
        peerDiscoveryManager ! PeerDiscoveryManager.Start
        eventually(getPeers(Guard).nodes shouldBe neighbours)
        (1 to neighbours.size).map(_ => getRandomPeer(Guard).node).toSet shouldBe neighbours
  }

  it should "not send any random node if discovery isn't started" taggedAs (UnitTest, NetworkTest) in test {
    new Fixture:
      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(reuseKnownNodes = true)

      (() => knownNodesStorage.getKnownNodes)
        .expects()
        .returning(sampleKnownUris)
        .once()

      override def test(): Unit =
        expectNoRandomPeer()
  }

  // --- EIP-1459 DNS seeding (H9): resolved off the actor, after Start, never ahead of it ---

  private val dnsDomain = "tree.test"

  /** A signed 2 x 3 tree; its six enodes are numbered 0 to 5. */
  private val dnsTree = new DnsTreeFixture.Tree(dnsDomain, branches = 2, leavesPerBranch = 3)

  /** The six enodes of a 2 x 3 in-memory tree, as the manager parses them. */
  private val dnsTreeNodes: Set[Node] =
    (0 until 6).map(i => Node.fromUri(new URI(DnsTreeFixture.enode(i)))).toSet

  it should "serve the static nodes without waiting for DNS, then take the DNS nodes as the walk finds them" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new Fixture:
      // The walk is held on its first leaf until the test opens the gate.
      val gate = new CountDownLatch(1)
      val added: java.util.Set[ENode] = ConcurrentHashMap.newKeySet[ENode]()

      override lazy val dnsLookup: DnsDiscovery.TxtLookup = new DnsTreeFixture.Stub(
        dnsTree.records,
        name => if dnsTree.isLeaf(name) then gate.await(30, TimeUnit.SECONDS)
      )

      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(
          discoveryEnabled = true,
          reuseKnownNodes = true,
          bootstrapNodes = sampleNodes,
          host = Some("127.0.0.1"),
          dnsTrees = Seq(dnsTree.url)
        )

      (() => knownNodesStorage.getKnownNodes).expects().returning(Set.empty[URI]).anyNumberOfTimes()
      (() => discoveryService.getRandomNodes).expects().returning(IO.pure(Set.empty[ENode])).anyNumberOfTimes()
      (() => discoveryService.getNodes).expects().returning(IO.pure(Set.empty[ENode])).anyNumberOfTimes()
      discoveryService.addNode.expects(*).onCall((node: ENode) => IO { added.add(node); () }).anyNumberOfTimes()

      override def test(): Unit =
        peerDiscoveryManager ! PeerDiscoveryManager.Start

        // Start has been handled and the DNS walk is stuck on its leaves: a manager that waited for DNS could not answer
        // this at all, and one that answered would have no DNS nodes in it yet.
        getPeers().nodes shouldBe sampleNodes
        added.size shouldBe 0

        gate.countDown()
        eventually {
          getPeers().nodes shouldBe (sampleNodes ++ dnsTreeNodes)
          added.size shouldBe dnsTreeNodes.size
        }
  }

  it should "enroll the DNS nodes that arrive before the discovery service has started, once it has" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new Fixture:
      val serviceGate = new CountDownLatch(1)
      val added: java.util.Set[ENode] = ConcurrentHashMap.newKeySet[ENode]()

      override lazy val dnsLookup: DnsDiscovery.TxtLookup =
        new DnsTreeFixture.Stub(dnsTree.records)

      override lazy val discoveryServiceResource: Resource[IO, NodeSource] =
        Resource.eval(IO.blocking(serviceGate.await(30, TimeUnit.SECONDS)).as(NodeSource.discv4(discoveryService)))

      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(
          discoveryEnabled = true,
          reuseKnownNodes = true,
          host = Some("127.0.0.1"),
          dnsTrees = Seq(dnsTree.url)
        )

      (() => knownNodesStorage.getKnownNodes).expects().returning(Set.empty[URI]).anyNumberOfTimes()
      (() => discoveryService.getRandomNodes).expects().returning(IO.pure(Set.empty[ENode])).anyNumberOfTimes()
      (() => discoveryService.getNodes).expects().returning(IO.pure(Set.empty[ENode])).anyNumberOfTimes()
      discoveryService.addNode.expects(*).onCall((node: ENode) => IO { added.add(node); () }).anyNumberOfTimes()

      override def test(): Unit =
        peerDiscoveryManager ! PeerDiscoveryManager.Start

        // The service is still starting, so these are candidates only: nothing can be enrolled yet.
        eventually {
          getPeers().nodes shouldBe dnsTreeNodes
        }
        added.size shouldBe 0

        serviceGate.countDown()
        eventually {
          added.size shouldBe dnsTreeNodes.size
        }
  }

  it should "leave out local addresses in a DNS list, unless it is on the local network itself" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    import DnsTreeFixture.FirstPublic
    val tree = new DnsTreeFixture.Tree(dnsDomain, branches = 1, leavesPerBranch = 3, firstNode = FirstPublic - 1)
    def takes(ownHost: Option[String], nodes: Range): Unit = test {
      new Fixture:
        override lazy val dnsLookup: DnsDiscovery.TxtLookup = new DnsTreeFixture.Stub(tree.records)
        override lazy val discoveryConfig: DiscoveryConfig = defaultConfig.copy(
          discoveryEnabled = false,
          reuseKnownNodes = true,
          host = ownHost,
          dnsTrees = Seq(tree.url)
        )
        override def test(): Unit =
          peerDiscoveryManager ! PeerDiscoveryManager.Start
          eventually(getPeers().nodes shouldBe nodes.map(i => Node.fromUri(new URI(DnsTreeFixture.enode(i)))).toSet)
    }
    takes(Some("192.168.1.1"), FirstPublic - 1 to FirstPublic + 1)
    takes(Some("81.9.9.9"), FirstPublic to FirstPublic + 1)
    // It may be a public one.
    takes(None, FirstPublic to FirstPublic + 1)
  }

  it should "walk DNS even with discovery disabled, and cancel the walk when stopped" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new Fixture:
      val reachedLeaf = new CountDownLatch(1)
      val never = new CountDownLatch(1)
      val interrupted = new AtomicBoolean(false)

      override lazy val dnsLookup: DnsDiscovery.TxtLookup = new DnsTreeFixture.Stub(
        dnsTree.records,
        name =>
          if dnsTree.isLeaf(name) then
            reachedLeaf.countDown()
            try never.await()
            catch
              case e: InterruptedException =>
                interrupted.set(true)
                throw e
      )

      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(
          discoveryEnabled = false,
          reuseKnownNodes = true,
          host = Some("127.0.0.1"),
          dnsTrees = Seq(dnsTree.url)
        )

      override def test(): Unit =
        peerDiscoveryManager ! PeerDiscoveryManager.Start
        reachedLeaf.await(30, TimeUnit.SECONDS) shouldBe true
        interrupted.get shouldBe false

        peerDiscoveryManager ! PeerDiscoveryManager.Stop
        eventually {
          interrupted.get shouldBe true
        }
  }

  it should "release the discovery service and stop its random-node feeder when stopped without a Stop message" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new Fixture:
      // Before this, only a Stop message released the service: a manager stopped by its parent or by the actor system
      // left the feeder fiber looking up nodes for the life of the JVM, logging into whatever ran next.
      val released = new AtomicBoolean(false)
      val lookups = new AtomicInteger(0)
      override lazy val discoveryServiceResource: Resource[IO, NodeSource] =
        Resource.make(IO.pure(NodeSource.discv4(discoveryService)))(_ => IO(released.set(true)))
      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = false)

      (() => discoveryService.getRandomNodes)
        .expects()
        .onCall(() => IO(lookups.incrementAndGet()).as(Set.empty[ENode]))
        .anyNumberOfTimes()

      override def test(): Unit =
        peerDiscoveryManager ! PeerDiscoveryManager.Start
        eventually(lookups.get should be > 0)
        released.get shouldBe false

        testKit.stop(peerDiscoveryManager, Guard)
        eventually(released.get shouldBe true)
  }

  it should "not use the runtime when it ends after a Stop, as that may be closed by then" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val isClosed = new AtomicBoolean(false)
    val refused = new AtomicInteger(0)
    val running = new AtomicInteger(0)
    val released = new AtomicBoolean(false)
    val compute = new ExecutionContext:
      override def execute(task: Runnable): Unit =
        if isClosed.get then
          refused.incrementAndGet()
          throw new RejectedExecutionException("closed")
        else
          running.incrementAndGet()
          IORuntime.global.compute.execute { () =>
            try task.run()
            finally running.decrementAndGet(): Unit
          }
      override def reportFailure(cause: Throwable): Unit = IORuntime.global.compute.reportFailure(cause)
    val closing = IORuntime.builder().setCompute(compute, () => ()).build()
    try
      test {
        new Fixture:
          override lazy val nodeRuntime: IORuntime = closing
          // Releasing the service takes a while, in which the manager serves no nodes already.
          override lazy val discoveryServiceResource: Resource[IO, NodeSource] =
            Resource.make(IO.pure(NodeSource.discv4(discoveryService)))(_ =>
              IO.sleep(300.millis) *> IO(released.set(true))
            )
          override lazy val discoveryConfig: DiscoveryConfig =
            defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = false)
          (() => discoveryService.getRandomNodes).expects().returning(IO.never).anyNumberOfTimes()
          (() => discoveryService.getNodes).expects().returning(IO.pure(sampleNodes.map(toENode))).anyNumberOfTimes()

          override def test(): Unit =
            peerDiscoveryManager ! PeerDiscoveryManager.Start
            eventually(getPeers(Guard).nodes should not be empty)
            peerDiscoveryManager ! PeerDiscoveryManager.Stop
            // Not when the nodes are gone: that is so while the service is still being released, on this runtime. What
            // the end of the release leads to is submitted before the task that ends it is over.
            eventually {
              released.get shouldBe true
              running.get shouldBe 0
            }
            isClosed.set(true)
            testKit.stop(peerDiscoveryManager, Guard)
            refused.get shouldBe 0
      }
    finally closing.shutdown()
  }

  it should "never offer a node without a TCP port" taggedAs (UnitTest, NetworkTest) in test {
    new Fixture:
      val discoveryOnly: Set[Node] = sampleNodes.map(_.copy(tcpPort = 0))
      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = true, bootstrapNodes = discoveryOnly)
      val dialable: Set[Node] = sampleKnownUris.map(uri => Node.fromUri(uri))

      (() => knownNodesStorage.getKnownNodes).expects().returning(Set.empty[URI]).once()
      (() => discoveryService.getRandomNodes)
        .expects()
        .returning(IO((discoveryOnly ++ dialable).map(toENode)))
        .anyNumberOfTimes()
      (() => discoveryService.getNodes)
        .expects()
        .returning(IO((discoveryOnly ++ dialable).map(toENode)))
        .atLeastOnce()

      override def test(): Unit =
        getPeers(Guard).nodes shouldBe empty
        peerDiscoveryManager ! PeerDiscoveryManager.Start
        eventually(getPeers(Guard).nodes shouldBe dialable)
        (1 to dialable.size).map(_ => getRandomPeer(Guard).node).toSet shouldBe dialable
  }

  /** The manager with its service running, on a clock that moves only when told to. */
  trait TimerFixture extends Fixture:
    // Its own name, so that the log lines of its actors can be told from those of other specs.
    private val systemName = s"DiscoveryTimers${TimerFixture.next()}"
    override lazy val testKit: ActorTestKit = ActorTestKit(systemName, ManualTime.config)
    lazy val manualTime: ManualTime = ManualTime()(using testKit.system)
    override lazy val discoveryConfig: DiscoveryConfig =
      defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = false, bootstrapNodes = sampleNodes)

    private val getNodesCount = new AtomicInteger(0)
    def nodesAsked(): Unit =
      val _ = getNodesCount.incrementAndGet()

    /** Whether only the manager asks discv4 for its nodes, and only once it runs. */
    def onlyManagerAsksV4: Boolean = true
    (() => discoveryService.getRandomNodes).expects().returning(IO.pure(Set.empty[ENode])).anyNumberOfTimes()
    (() => discoveryService.getNodes)
      .expects()
      .returning(IO { if onlyManagerAsksV4 then nodesAsked(); Set.empty[ENode] })
      .anyNumberOfTimes()

    def enrolled(): Unit = status.v4.publish(DiscoveryStats.Table.Empty.copy(bootnodes = 2, bootnodesAnswered = 1))

    /** Move the clock, and wait until the manager has handled what that caused. */
    def pass(time: FiniteDuration): Unit =
      manualTime.timePasses(time)
      val _ = getPeers(Guard)

    /** The lines of the manager at INFO and above while `f` ran, from the moment its service was running. */
    def logged(f: => Unit): List[ILoggingEvent] =
      val _ = manualTime // before the manager starts its timers
      peerDiscoveryManager ! PeerDiscoveryManager.Start
      eventually {
        getPeers(Guard)
        getNodesCount.get should be > 0
      }
      val (_, events) = LogCapture.captureFrom(
        LogCapture.callingThreadOr(systemName),
        "com.chipprbots.ethereum.network.discovery.PeerDiscoveryManager"
      )(f)
      events.filter(_.getLevel.isGreaterOrEqual(Level.INFO))

  object TimerFixture:
    private val count = new AtomicInteger(0)
    def next(): Int = count.incrementAndGet()

  it should "warn once if no bootstrap node has answered after 60 s, and still report a later enrolment" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new TimerFixture:
      override def test(): Unit =
        logged(pass(59.seconds)) shouldBe empty

        val overdue = logged(pass(10.minutes))
        overdue.map(_.getLevel) shouldBe List(Level.WARN)
        val message = overdue.head.getFormattedMessage
        message should include("v4")
        sampleNodes.foreach(node => message should include(node.addr.getHostAddress))

        val late = logged {
          enrolled()
          pass(1.second)
          pass(10.minutes)
        }
        late.map(_.getLevel) shouldBe List(Level.INFO)
        late.head.getFormattedMessage should include("bootnodesAnswered=1 bootnodes=2")
  }

  it should "report enrolment once, and not warn after it" taggedAs (UnitTest, NetworkTest) in test {
    new TimerFixture:
      override def test(): Unit =
        val events = logged {
          enrolled()
          pass(1.second)
          pass(10.minutes)
        }
        events.map(_.getLevel) shouldBe List(Level.INFO)
  }

  it should "not warn if a bootstrap node answered just before the time was up" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new TimerFixture:
      override def test(): Unit =
        val events = logged {
          enrolled()
          peerDiscoveryManager ! PeerDiscoveryManager.EnrolmentOverdue // before the next look at the answers
          pass(1.second)
        }
        events.map(_.getLevel) shouldBe List(Level.INFO)
  }

  /** Both protocols, or discv5 alone. */
  trait V5Fixture extends TimerFixture:
    def v4Runs: Boolean = true
    // Its search does too, to tell discv5 of them, and that begins before the manager runs.
    override def onlyManagerAsksV4: Boolean = false
    val service: v5.DiscoveryService = new v5.DiscoveryService:
      override def lookup: IO[Vector[v5.DiscoveryService.Found]] = IO.pure(Vector.empty)
      override def nodes: IO[Vector[v5.Contact]] = IO { nodesAsked(); Vector.empty }
      override def offer(nodes: Vector[v5.Contact], source: v5.NodeTable.Source): IO[Unit] = IO.unit
      override def arrived(node: v5.Contact, observed: InetSocketAddress): Boolean = true
      override def isCaller(node: v5.NodeId): Boolean = false
      override def connected(node: v5.NodeId): IO[Unit] = IO.unit
      override def recordsFor(distances: List[Int], limit: Int, asker: InetAddress): List[EthereumNodeRecord] = Nil
    override lazy val discoveryServiceResource: Resource[IO, NodeSource] = Resource.pure(
      NodeSource(
        Option.when(v4Runs)(discoveryService),
        Some(new NodeSource.Discv5(service, None, status.v5Nodes, 1.second))
      )
    )
    override lazy val discoveryConfig: DiscoveryConfig = defaultConfig.copy(
      discoveryEnabled = true,
      reuseKnownNodes = false,
      discv5Enabled = true,
      bootstrapNodes = sampleNodes,
      discoveryStartNodes = sampleNodes.map(n => BootstrapNode(toENode(n), None))
    )

  it should "warn of discv4 if only discv5 has enrolled, and only report discv5 if only discv4 has" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    def reports(silent: String, answers: String, level: Level): Unit = test {
      new V5Fixture:
        override def test(): Unit =
          val lines = logged {
            (if answers == "v5" then status.v5Nodes else status.v4)
              .publish(DiscoveryStats.Table.Empty.copy(bootnodes = 2, bootnodesAnswered = 1))
            pass(1.second)
            pass(60.seconds)
          }
          lines.map(_.getLevel) shouldBe List(Level.INFO, level)
          lines.head.getFormattedMessage should include(s"protocol=$answers")
          lines.last.getFormattedMessage should include(s"protocol=$silent")
          lines.last.getFormattedMessage should include(s"Over $answers one did")
    }
    reports(silent = "v5", answers = "v4", Level.INFO)
    reports(silent = "v4", answers = "v5", Level.WARN)
  }

  it should "report on discv5 alone, also where discv4 is on but did not start" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new V5Fixture:
      override def v4Runs: Boolean = false
      override def test(): Unit =
        val warnings = logged(pass(60.seconds))
        warnings.map(_.getLevel) shouldBe List(Level.WARN)
        warnings.head.getFormattedMessage should include("protocol=v5")
        val probe = testKit.createTestProbe[PeerDiscoveryManager.RandomNodeInfo]()
        val statusLines = logged {
          peerDiscoveryManager ! PeerDiscoveryManager.GetRandomNodeInfoReq(probe.ref)
          pass(5.minutes)
        }.map(_.getFormattedMessage)
        statusLines should have size 1
        statusLines.head should include("protocol=v5")
  }

  it should "report on each protocol that runs, in warnings, enrolments and status lines" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new V5Fixture:
      private val record = BootstrapNode(toENode(sampleKnownUris.map(uri => Node.fromUri(uri)).head), None)
      override lazy val discoveryConfig: DiscoveryConfig = defaultConfig.copy(
        discoveryEnabled = true,
        reuseKnownNodes = false,
        discv5Enabled = true,
        bootstrapNodes = sampleNodes,
        discoveryStartNodes = sampleNodes.map(n => BootstrapNode(toENode(n), None)) + record
      )

      override def test(): Unit =
        val warning = logged(pass(60.seconds)).map(_.getFormattedMessage)
        warning should have size 2
        warning.head should include("protocol=v4")
        warning.last should include("protocol=v5")
        warning.foreach(_ should include("Check that UDP is not blocked"))
        // The one that only discv5 can use is named there only.
        val onlyV5 = record.node.address.ip.getHostAddress
        warning.map(_.contains(onlyV5)) shouldBe List(false, true)
        sampleNodes.foreach(n => warning.foreach(_ should include(n.addr.getHostAddress)))

        def answered(stats: DiscoveryStats): Unit =
          stats.publish(DiscoveryStats.Table.Empty.copy(bootnodes = 3, bootnodesAnswered = 1))
        val enrolments = logged {
          answered(status.v5Nodes)
          pass(1.second)
          answered(status.v4)
          pass(1.second)
          pass(1.second)
        }.map(_.getFormattedMessage)
        enrolments should have size 2
        enrolments.head should include("protocol=v5")
        enrolments.last should include("protocol=v4")

        val probe = testKit.createTestProbe[PeerDiscoveryManager.RandomNodeInfo]()
        val statusLines = logged {
          peerDiscoveryManager ! PeerDiscoveryManager.GetRandomNodeInfoReq(probe.ref)
          pass(5.minutes)
        }.map(_.getFormattedMessage)
        statusLines should have size 2
        statusLines.head should include("protocol=v4")
        statusLines.last should include("protocol=v5")
  }

  it should "log its status every 5 minutes, but only while the node asks for peers" taggedAs (
    UnitTest,
    NetworkTest
  ) in test {
    new TimerFixture:
      override lazy val discoveryConfig: DiscoveryConfig =
        defaultConfig.copy(discoveryEnabled = true, reuseKnownNodes = false)

      def askForPeer(): Unit =
        val probe = testKit.createTestProbe[PeerDiscoveryManager.RandomNodeInfo]()
        peerDiscoveryManager ! PeerDiscoveryManager.GetRandomNodeInfoReq(probe.ref)

      override def test(): Unit =
        val events = logged {
          pass(5.minutes)
          askForPeer()
          pass(5.minutes)
          pass(5.minutes)
        }
        events.map(_.getFormattedMessage.takeWhile(_ != ':')) shouldBe List("Discovery status")
        events.head.getFormattedMessage should include("no-tcp=0")
  }
