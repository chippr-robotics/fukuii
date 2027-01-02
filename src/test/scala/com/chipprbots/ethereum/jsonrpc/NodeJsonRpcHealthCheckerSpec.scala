package com.chipprbots.ethereum.jsonrpc

import java.time.Duration

import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit
import org.apache.pekko.actor.typed.scaladsl.Behaviors
import org.apache.pekko.util.Timeout

import cats.effect.IO
import cats.effect.unsafe.implicits.global

import scala.concurrent.duration.*

import org.scalamock.scalatest.MockFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.admin.NotReady
import com.chipprbots.ethereum.admin.Verdict
import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.jsonrpc.NodeJsonRpcHealthChecker.JsonRpcHealthConfig
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.AsyncConfig
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

/** What the health endpoints of the JSON-RPC server say of a sync that has stopped (T358, B-1149). */
class NodeJsonRpcHealthCheckerSpec extends AnyFlatSpec with Matchers with MockFactory with BeforeAndAfterAll:

  private val testKit = ActorTestKit()
  private given BlockchainConfig = Config.blockchains.blockchainConfig
  override def afterAll(): Unit = testKit.shutdownTestKit()

  private def checker(
      status: SyncProtocol.Status,
      block: Option[BlockResponse] = None,
      verdict: IO[Verdict] = IO.pure(Verdict(Nil)),
      noUpdate: Duration = Duration.ofSeconds(60)
  ): NodeJsonRpcHealthChecker =
    val controller = testKit.spawn(Behaviors.receiveMessage[SyncController.Command] {
      case SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo)) =>
        replyTo ! status
        Behaviors.same
      case _ => Behaviors.same
    })
    val net = mock[NetService]
    (net.peerCount).expects(*).returning(IO.pure(Right(NetService.PeerCountResponse(3)))).anyNumberOfTimes()
    val blocks = mock[EthBlocksService]
    (blocks.getBlockByNumber)
      .expects(*)
      .returning(IO.pure(Right(EthBlocksService.BlockByNumberResponse(block))))
      .anyNumberOfTimes()
    new NodeJsonRpcHealthChecker(
      net,
      blocks,
      controller,
      JsonRpcHealthConfig(noUpdateDurationThreshold = noUpdate, syncingStatusThreshold = 10),
      AsyncConfig(Timeout(10.seconds)),
      testKit.system.scheduler,
      verdict
    )

  "The health checks" should "fail with the reason when the sync has stopped" taggedAs UnitTest in {
    val why = "this archive waits for its operator"
    val node = checker(SyncProtocol.Status.Stopped(why))
    val health = node.healthCheck.unsafeRunSync()
    health.isOK shouldBe false
    Seq("syncStatus", "bestKnownBlock", "bestFetchingBlock", "updateStatus").foreach { name =>
      withClue(name)(health.checks.find(_.name == name).flatMap(_.info).getOrElse("") should include(why))
    }
    val ready = node.readinessCheck().unsafeRunSync()
    ready.isOK shouldBe false
    ready.checks.find(_.name == "updateStatus").flatMap(_.info).getOrElse("") should include(why)
  }

  "The readiness check" should "refuse for what /ready refuses for, with its reasons (B-1336)" taggedAs UnitTest in {
    val block = Some(BlockResponse(Fixtures.Blocks.ValidBlock.block))
    def ready(why: IO[Verdict]) =
      checker(SyncProtocol.Status.SyncDone, block, why).readinessCheck().unsafeRunSync()
    val good = ready(IO.pure(Verdict(Nil)))
    good.checks.map(c => c.name -> c.isOK) shouldBe
      List("peerCount" -> true, "bestStoredBlock" -> true, "updateStatus" -> true, "head" -> true)
    val bad = ready(
      IO.pure(
        Verdict(List(NotReady(NotReady.HeadOld, "the head is old"), NotReady(NotReady.NoPeers, "no peer is connected")))
      )
    )
    bad.isOK shouldBe false
    bad.checks.filterNot(_.isOK).map(c => c.name -> c.info) shouldBe
      List("head" -> Some("the head is old; no peer is connected"))
    // a judge that fails is not a node that is ready
    ready(IO.raiseError(new RuntimeException("the store is closed"))).isOK shouldBe false
  }

  it should "answer as 1.0.x did where the strict rules are not in force" taggedAs UnitTest in {
    val stored = Some(BlockResponse(Fixtures.Blocks.ValidBlock.block))
    // what /ready refuses and waives then, which this path did not know of; a drain and a fence are new to it
    val told = List(
      Verdict(Nil, strict = false),
      Verdict(Nil, List(NotReady(NotReady.HeadOld, "the head is old")), strict = false),
      Verdict(List(NotReady(NotReady.Behind, "70 blocks behind")), Nil, strict = false)
    )
    for
      verdict <- told
      block <- List(stored, None)
      status <- List(SyncProtocol.Status.SyncDone, SyncProtocol.Status.NotSyncing, SyncProtocol.Status.Stopped("why"))
      late <- List(false, true)
    do
      // a threshold of zero: the second look at the same block is too late
      val node =
        checker(status, block, IO.pure(verdict), if late then Duration.ZERO else Duration.ofSeconds(60))
      if late then node.readinessCheck().unsafeRunSync(): Unit
      val said = node.readinessCheck().unsafeRunSync()
      val own = said.checks.filterNot(_.name == "head")
      own.map(_.name) shouldBe List("peerCount", "bestStoredBlock", "updateStatus")
      withClue(s"$verdict $status ${block.isDefined} $late: ") {
        said.isOK shouldBe own.forall(_.isOK)
        said.isOK shouldBe (block.isDefined && !late && !status.isInstanceOf[SyncProtocol.Status.Stopped])
      }
      said.checks.find(_.name == "head").flatMap(_.info).isDefined shouldBe
        (verdict.notReady.nonEmpty || verdict.waived.nonEmpty)
    val drained = Verdict(List(NotReady(NotReady.Lifecycle, "the node is draining")), strict = false)
    checker(SyncProtocol.Status.SyncDone, stored, IO.pure(drained)).readinessCheck().unsafeRunSync().isOK shouldBe false
  }

  it should "leave /healthcheck as it was: a probe that restarts a node on it must not begin to" taggedAs UnitTest in {
    val block = Some(BlockResponse(Fixtures.Blocks.ValidBlock.block))
    val old = IO.pure(Verdict(List(NotReady(NotReady.HeadOld, "the head is old"))))
    val checks = checker(SyncProtocol.Status.SyncDone, block, old).healthCheck.unsafeRunSync().checks
    checks.map(_.name) shouldBe
      List("peerCount", "bestStoredBlock", "bestKnownBlock", "bestFetchingBlock", "updateStatus", "syncStatus")
    checks.find(_.name == "updateStatus").map(_.isOK) shouldBe Some(true)
  }
