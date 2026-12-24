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

import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.jsonrpc.NodeJsonRpcHealthChecker.JsonRpcHealthConfig
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.AsyncConfig

/** What the health endpoints of the JSON-RPC server say of a sync that has stopped (T358, B-1149). */
class NodeJsonRpcHealthCheckerSpec extends AnyFlatSpec with Matchers with MockFactory with BeforeAndAfterAll:

  private val testKit = ActorTestKit()
  override def afterAll(): Unit = testKit.shutdownTestKit()

  private def checker(status: SyncProtocol.Status): NodeJsonRpcHealthChecker =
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
      .returning(IO.pure(Right(EthBlocksService.BlockByNumberResponse(None))))
      .anyNumberOfTimes()
    new NodeJsonRpcHealthChecker(
      net,
      blocks,
      controller,
      JsonRpcHealthConfig(noUpdateDurationThreshold = Duration.ofSeconds(60), syncingStatusThreshold = 10),
      AsyncConfig(Timeout(10.seconds)),
      testKit.system.scheduler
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
