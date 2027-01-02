package com.chipprbots.ethereum.network.discovery

import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.Resource
import cats.effect.unsafe.IORuntime

import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*
import scala.util.Using

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import com.chipprbots.scalanet.discovery.ethereum.DiscoveryStats
import org.scalatest.BeforeAndAfterAll
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.LongPatience
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.db.storage.KnownNodesStorage
import com.chipprbots.ethereum.network.StaticNodesLoader
import com.chipprbots.ethereum.testing.LogCapture
import com.chipprbots.ethereum.testing.ShippedLogback
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config
import com.chipprbots.ethereum.utils.NodeStatus
import com.chipprbots.ethereum.utils.ServerStatus

/** What an operator reads of discovery with the shipped `logback.xml` (B-1331), whose package level is ERROR: each test
  * takes the lines the code really logs and asks the shipped file whether their loggers write them.
  */
class ShippedDiscoveryLoggingSpec
    extends AnyFlatSpec
    with Matchers
    with Eventually
    with LongPatience
    with BeforeAndAfterAll:

  // Its own threads and actor system, so that what other specs log meanwhile is not captured.
  private val Name = "shipped-discovery-logging"
  private val threads = new AtomicInteger
  private val pool = Executors.newFixedThreadPool(4, task => new Thread(task, s"$Name-${threads.incrementAndGet()}"))
  private given runtime: IORuntime =
    IORuntime.builder().setCompute(ExecutionContext.fromExecutor(pool), () => ()).build()

  override protected def afterAll(): Unit =
    runtime.shutdown()
    pool.shutdown()
    super.afterAll()

  private val loopback = InetAddress.getByName("127.0.0.1")

  private object Builder extends DiscoveryServiceBuilder

  /** A UDP port that was free a moment ago. Only [[listening]] relies on it, and takes another if it no longer is. */
  private def anyPort(): Int = Using.resource(new DatagramSocket(0, loopback))(_.getLocalPort)

  /** A node on the loopback interface. `v4Boot` and `v5Boot` are where each protocol starts from. With `port` 0 the
    * system picks one as the node binds, which does for a node that nobody else has to find.
    */
  final private class TestNode(
      val port: Int = 0,
      discv4: Boolean = true,
      discv5: Boolean = true,
      v4Boot: Option[Node] = None,
      v5Boot: Option[Node] = None
  ):
    private val key = crypto.generateKeyPair(new SecureRandom)
    val status: DiscoveryStatus = DiscoveryStatus()
    private val holder =
      new AtomicReference(NodeStatus(key, ServerStatus.NotListening, ServerStatus.NotListening))
    val node: Node = Node(ByteString(holder.get.nodeId), loopback, port, port)
    val config: DiscoveryConfig = DiscoveryConfig(Config.config, Set.empty, useBootstrapNodes = true).copy(
      discoveryEnabled = true,
      host = Some("127.0.0.1"),
      interface = "127.0.0.1",
      port = port,
      reuseKnownNodes = false,
      bootstrapNodes = v4Boot.toSet,
      discoveryStartNodes = v5Boot.toSet.flatMap(BootstrapNode.fromNode(_).toOption),
      discv4Enabled = discv4,
      discv5Enabled = discv5,
      discv5RequestTimeout = 10.seconds
    )
    val resource: Resource[IO, NodeSource] =
      Builder.discoveryServiceResource(
        config,
        port,
        holder,
        null.asInstanceOf[KnownNodesStorage], // not used: reuseKnownNodes = false
        status = status
      )

  /** A node that listens, for others to start from. */
  private def listening(discv4: Boolean = true, attempts: Int = 5): Resource[IO, Node] =
    Resource.eval(IO.blocking(anyPort())).flatMap { port =>
      val boot = new TestNode(port, discv4 = discv4)
      val started = boot.resource.map(_ => boot.node)
      if attempts <= 1 then started else started.handleErrorWith((_: Throwable) => listening(discv4, attempts - 1))
    }

  private def logged(run: => Unit): List[ILoggingEvent] =
    LogCapture.captureFrom(LogCapture.callingThreadOr(Name), "com.chipprbots.ethereum.network.discovery")(run)._2

  private def warnings(events: List[ILoggingEvent]): List[String] =
    events.filter(_.getLevel.isGreaterOrEqual(Level.WARN)).map(_.getFormattedMessage)

  /** The messages of this spec's own threads in an open capture: other specs start managers too. */
  private def ours(capture: LogCapture.Capture): List[String] =
    capture.events.filter(_.getThreadName.startsWith(Name)).map(_.getFormattedMessage)

  private def withManager(node: TestNode)(run: (ActorTestKit, ActorRef[PeerDiscoveryManager.Command]) => Unit): Unit =
    val testKit = ActorTestKit(Name)
    try
      val manager = testKit.spawn(
        PeerDiscoveryManager(
          localNodeId = node.node.id,
          discoveryConfig = node.config,
          knownNodesStorage = null.asInstanceOf[KnownNodesStorage],
          discoveryServiceResource = node.resource,
          status = node.status
        )(using runtime)
      )
      manager ! PeerDiscoveryManager.Start
      run(testKit, manager)
    finally testKit.shutdownTestKit()

  /** Start `node`, wait until bootstrap nodes have answered over the protocols of `answering`, and let the time for the
    * others run out. Returns what was logged.
    */
  private def enrol(node: TestNode)(answering: DiscoveryStats*): List[ILoggingEvent] =
    LogCapture
      .captureFrom(LogCapture.callingThreadOr(Name), "com.chipprbots.ethereum.network.discovery") {
        val started = LogCapture.open("com.chipprbots.ethereum.network.discovery.PeerDiscoveryManager")
        try
          withManager(node) { (testKit, manager) =>
            // The manager takes the tick only once discovery has started.
            eventually(ours(started).should(contain("Peer discovery started.")))
            eventually(answering.foreach(stats => stats.table.bootnodesAnswered.should(be > 0)))
            val probe = testKit.createTestProbe[PeerDiscoveryManager.DiscoveredNodesInfo]()
            manager ! PeerDiscoveryManager.EnrolmentOverdue
            manager ! PeerDiscoveryManager.GetDiscoveredNodesInfoReq(probe.ref)
            val _ = probe.receiveMessage(10.seconds)
            // Each enrolment is reported at the next look at the answers, up to a second later.
            eventually(ours(started).count(_.startsWith("Discovery enrolled")).shouldBe(answering.size))
          }
        finally started.close()
      }
      ._2

  "The shipped logback.xml" should "show that discovery cannot start on a port that is taken" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val events = logged {
      Using.resource(new DatagramSocket(0, loopback)) { held =>
        val node = new TestNode(held.getLocalPort)
        val manager = LogCapture.open("com.chipprbots.ethereum.network.discovery.PeerDiscoveryManager")
        try withManager(node)((_, _) => eventually(ours(manager).mkString.should(include("Failed to start"))))
        finally manager.close()
      }
    }
    warnings(ShippedLogback.shown(events)).mkString should include("Failed to start peer discovery")
  }

  it should "show that one protocol cannot start, whether it is on or off" taggedAs UnitTest in {
    val fails = Resource.eval(IO.raiseError[Unit](new IOException("taken")))
    val events = logged {
      DiscoveryServiceBuilder.startEach(Some(Resource.unit[IO]), Some(fails)).use_.unsafeRunSync()
      DiscoveryServiceBuilder.startEach(Some(fails), Some(Resource.unit[IO])).use_.unsafeRunSync()
      DiscoveryServiceBuilder.startIfPossible(fails, "told of no others").use_.unsafeRunSync()
    }
    warnings(ShippedLogback.shown(events)) shouldBe List(
      "discv5 cannot start; discovery goes on without it",
      "discv4 cannot start; discovery goes on without it",
      "told of no others"
    )
  }

  it should "show a bootstrap node that cannot be used and a configured name with no address" taggedAs UnitTest in {
    val events = logged {
      NodeParser.parseNodes(Set("enode://nonsense"))
      NodeParser.parseBootstrapNodes(Set("enr:nonsense"))
      val _ = LocalEndpoints.resolve(List("[no-address"))
    }
    val shown = warnings(ShippedLogback.shown(events))
    shown should have size 3
    shown(0) should startWith("Unable to parse node")
    shown(1) should startWith("Unable to use bootstrap node")
    shown(2) should startWith("Cannot find the address")
  }

  it should "show a static node that cannot be used" taggedAs UnitTest in {
    val datadir = Files.createTempDirectory("shipped-static-nodes")
    val file = datadir.resolve(StaticNodesLoader.FileName)
    try
      val events = LogCapture
        .captureFrom(LogCapture.callingThread, StaticNodesLoader.getClass.getName) {
          Files.writeString(file, """["http://nonsense", 5]""")
          StaticNodesLoader.load(datadir)
          Files.writeString(file, "{}")
          val _ = StaticNodesLoader.load(datadir)
        }
        ._2
      val shown = warnings(ShippedLogback.shown(events))
      shown should have size 3
      shown(0) should startWith("Skipping invalid enode URL")
      shown(1) should startWith("Skipping non-string entry")
      shown(2) should include("must contain a JSON array")
    finally
      Files.delete(file)
      Files.delete(datadir)
  }

  it should "warn when a bootstrap node answers over discv5 and none over discv4" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    val events = listening(discv4 = false)
      .use { boot =>
        val node = new TestNode(v4Boot = Some(boot), v5Boot = Some(boot))
        IO.blocking(enrol(node)(node.status.v5Nodes))
      }
      .unsafeRunSync()
    val shown = warnings(ShippedLogback.shown(events))
    shown should have size 1
    shown.head should include("protocol=v4")
    shown.head should include("Over v5 one did, so UDP gets through. Check this machine's clock")
  }

  it should "only inform when a bootstrap node answers over discv4 and none over discv5" taggedAs (
    UnitTest,
    NetworkTest
  ) in {
    // Nobody reads what is sent there.
    val events = Using.resource(new DatagramSocket(0, loopback)) { held =>
      val silent = new TestNode(held.getLocalPort).node
      listening()
        .use { boot =>
          val node = new TestNode(v4Boot = Some(boot), v5Boot = Some(silent))
          IO.blocking(enrol(node)(node.status.v4))
        }
        .unsafeRunSync()
    }
    val shown = ShippedLogback.shown(events)
    warnings(shown) shouldBe empty
    shown.map(_.getFormattedMessage).mkString("\n") should include("Over v4 one did, so these may not speak it.")
  }

  it should "show no warning for a healthy start" taggedAs (UnitTest, NetworkTest) in {
    val events = listening()
      .use { boot =>
        val node = new TestNode(v4Boot = Some(boot), v5Boot = Some(boot))
        IO.blocking(enrol(node)(node.status.v4, node.status.v5Nodes))
      }
      .unsafeRunSync()
    val shown = ShippedLogback.shown(events)
    warnings(shown) shouldBe empty
    shown.map(_.getFormattedMessage).mkString("\n") should include("Discovery enrolled: protocol=v4")
  }
