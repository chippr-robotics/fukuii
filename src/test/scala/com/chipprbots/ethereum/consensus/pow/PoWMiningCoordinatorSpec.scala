package com.chipprbots.ethereum.consensus.pow

import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.actor.ActorRef
import org.apache.pekko.actor.ActorSystem as ClassicSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.LoggingTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.testkit.TestActor
import org.apache.pekko.testkit.TestProbe
import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.*

import org.bouncycastle.util.encoders.Hex
import org.scalamock.handlers.CallHandler4
import org.scalamock.handlers.CallHandler6
import org.scalatest.freespec.AnyFreeSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.Timeouts
import com.chipprbots.ethereum.blockchain.sync.SyncController
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol
import com.chipprbots.ethereum.blockchain.sync.SyncProtocol.MinedBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.consensus.mining.CoinbaseProvider
import com.chipprbots.ethereum.consensus.pow.PoWMiningCoordinator.*
import com.chipprbots.ethereum.consensus.pow.PoWMiningCoordinator.MiningMode.*
import com.chipprbots.ethereum.consensus.pow.blocks.PoWBlockGenerator
import com.chipprbots.ethereum.consensus.pow.miners.Miner
import com.chipprbots.ethereum.consensus.pow.miners.MinerProtocol
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.MptStorage
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.jsonrpc.EthMiningService
import com.chipprbots.ethereum.jsonrpc.EthMiningService.SubmitHashRateResponse
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.ommers.OmmersPool
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.PendingTransactionsManager
import com.chipprbots.ethereum.utils.BlockchainConfig

// SCALA 3 MIGRATION: Fixed by refactoring MinerSpecSetup to use abstract mock members pattern.
// ACTOR SYSTEM FIX: TestSetup now overrides classicSystem to use ScalaTestWithActorTestKit's
// actor system (converted to classic), preventing actor system conflicts between the test kit
// and MinerSpecSetup.
class PoWMiningCoordinatorSpec
    extends ScalaTestWithActorTestKit
    with AnyFreeSpecLike
    with Matchers
    with org.scalamock.scalatest.MockFactory:

  "PoWMinerCoordinator actor" - {
    // Spec 029 slice 7: `app_pow_miner_running`, the internal miner's own on/off for the TUI. These tests come first in
    // the suite, so no coordinator another test left stopping can write the process-wide flag while they read it. Each
    // waits for its coordinator to terminate and leaves the flag at 0.
    "the miner-running gauge" - {
      def running: Long = PoWMiningMetrics.minerRunning.value().toLong

      "reads 1 once recurrent mining has started, and 0 after StopMining" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"MinerRunningStop-${System.nanoTime()}"
        val probe: TestProbe = TestProbe()
        val testMiner = new InstantMiner(blockCreator, sync.ref, ethMiningService)
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] = testKit.spawn(
          PoWMiningCoordinator(
            sync.ref,
            ethMiningService,
            blockCreator,
            blockchainReader,
            this,
            work = templateWork,
            etherbase = () => etherbaseChosen,
            minerOpt = Some(testMiner)
          ),
          coordinatorName
        )
        probe.watch(coordinator.ref.toClassic)
        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()
        setBlockForMining(parentBlock)
        PoWMiningMetrics.recordMinerRunning(false)

        coordinator ! SetMiningMode(RecurrentMining)
        // A mined block means the coordinator handled SetMiningMode, which writes the flag before its first MineNext.
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]
        running shouldBe 1L

        coordinator ! StopMining
        // B-279: the coordinator pauses, it does not end; the flag reads 0 once it has handled the stop.
        eventually(running shouldBe 0L)
        testKit.stop(coordinator, Timeouts.veryLongTimeout)
        running shouldBe 0L

      "reads 0 after the coordinator is stopped from outside while mining" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"MinerRunningKilled-${System.nanoTime()}"
        val testMiner = new InstantMiner(blockCreator, sync.ref, ethMiningService)
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] = testKit.spawn(
          PoWMiningCoordinator(
            sync.ref,
            ethMiningService,
            blockCreator,
            blockchainReader,
            this,
            work = templateWork,
            etherbase = () => etherbaseChosen,
            minerOpt = Some(testMiner)
          ),
          coordinatorName
        )
        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()
        setBlockForMining(parentBlock)
        PoWMiningMetrics.recordMinerRunning(false)

        coordinator ! SetMiningMode(RecurrentMining)
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]
        running shouldBe 1L

        // No StopMining: only the PostStop handler of the recurrent behaviour can clear the flag. `stop` returns once
        // the actor has terminated, and PostStop runs before that.
        testKit.stop(coordinator, Timeouts.veryLongTimeout)
        running shouldBe 0L

      "reads 0 after a coordinator that fails before it was told to mine has stopped" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"MinerRunningFailed-${System.nanoTime()}"
        val probe: TestProbe = TestProbe()
        probe.watch(coordinator.ref.toClassic)
        // Set by the test, so that only the initial behaviour's PostStop handler can bring it back to 0.
        PoWMiningMetrics.recordMinerRunning(true)

        LoggingTestKit.error("StopMining").expect {
          coordinator ! StopMining
        }
        probe.expectTerminated(coordinator.ref.toClassic)
        running shouldBe 0L
    }

    "should throw exception when starting with other message than StartMining(mode)" taggedAs (
      UnitTest,
      ConsensusTest,
      SlowTest
    ) in new TestSetup:
      override def coordinatorName = "FailedCoordinator"
      LoggingTestKit.error("StopMining").expect {
        coordinator ! StopMining
      }

    "should start recurrent mining when receiving message StartMining(RecurrentMining)" taggedAs (
      UnitTest,
      ConsensusTest,
      SlowTest
    ) in new TestSetup:
      override def coordinatorName = "RecurrentMiningSetup"
      setBlockForMining(parentBlock)

      coordinator ! SetMiningMode(RecurrentMining)

      // Give the coordinator time to process the message using expectNoMessage instead of Thread.sleep
      sync.expectNoMessage(100.millis)

      coordinator ! StopMining

    "should start on demand mining when receiving message StartMining(OnDemandMining)" taggedAs (
      UnitTest,
      ConsensusTest,
      SlowTest
    ) in new TestSetup:
      override def coordinatorName = "OnDemandMining"

      coordinator ! SetMiningMode(OnDemandMining)

      // Give the coordinator time to process the message using expectNoMessage instead of Thread.sleep
      sync.expectNoMessage(100.millis)

      coordinator ! StopMining

    "in Recurrent Mining" - {
      // DELETED (P10): "MineNext starts EthashMiner"
      // The mock for PoWBlockGenerator.generateBlock was never set up, so EthashMiner fired a
      // TestFailedException inside its processMining Future on every run. The exception was swallowed
      // by EthashMiner's error handler, so the test "passed" while emitting a spurious ERROR log.
      // Full recurrent mining coverage is provided by "Miners mine recurrently" (InstantMiner).

      "Miners mine recurrently" taggedAs (UnitTest, ConsensusTest, SlowTest) in new TestSetup:
        override def coordinatorName: String = s"AutomaticMining-${System.nanoTime()}"
        val probe: TestProbe = TestProbe()
        val testMiner = new InstantMiner(blockCreator, sync.ref, ethMiningService)
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] = testKit.spawn(
          PoWMiningCoordinator(
            sync.ref,
            ethMiningService,
            blockCreator,
            blockchainReader,
            this,
            work = templateWork,
            etherbase = () => etherbaseChosen,
            minerOpt = Some(testMiner)
          ),
          coordinatorName
        )
        probe.watch(coordinator.ref.toClassic)

        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()
        setBlockForMining(parentBlock)
        coordinator ! SetMiningMode(RecurrentMining)

        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]

        coordinator ! StopMining // B-279: pauses; the test ends the actor itself
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      "Continue to attempt to mine if blockchainReader.getBestBlock return None" taggedAs (
        UnitTest,
        ConsensusTest,
        SlowTest
      ) in new TestSetup:
        override def coordinatorName: String = s"AlwaysAttemptToMine-${System.nanoTime()}"
        val probe: TestProbe = TestProbe()
        val testMiner = new InstantMiner(blockCreator, sync.ref, ethMiningService)
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] = testKit.spawn(
          PoWMiningCoordinator(
            sync.ref,
            ethMiningService,
            blockCreator,
            blockchainReader,
            this,
            work = templateWork,
            etherbase = () => etherbaseChosen,
            minerOpt = Some(testMiner),
            notReadyRetryDelay = 100.millis
          ),
          coordinatorName
        )
        probe.watch(coordinator.ref.toClassic)

        (() => blockchainReader.getBestBlock).expects().returns(None).twice()
        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()

        setBlockForMining(parentBlock)
        coordinator ! SetMiningMode(RecurrentMining)

        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]

        coordinator ! StopMining // B-279: pauses; the test ends the actor itself
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      // B-424: a node that cannot mine asked again at once, and logged an ERROR each time: 19 k a second, 90 M lines over
      // an 80-minute SNAP sync on Mordor.
      "waits without spinning while there is no best block, and mines once there is one" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"NoBestBlockWaits-${System.nanoTime()}"
        val probe: TestProbe = TestProbe()
        val testMiner = new InstantMiner(blockCreator, sync.ref, ethMiningService)
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] =
          spawnWaiting(coordinatorName, testMiner)
        probe.watch(coordinator.ref.toClassic)

        @volatile var best: Option[Block] = None
        val bestBlockReads = new AtomicInteger(0)
        (() => blockchainReader.getBestBlock)
          .expects()
          .onCall { () =>
            bestBlockReads.incrementAndGet()
            best
          }
          .anyNumberOfTimes()
        setBlockForMining(parentBlock)
        coordinator ! SetMiningMode(RecurrentMining)

        sync.expectNoMessage(1.second)
        testMiner.turns.get() shouldBe 0
        // One read every 100 ms: about ten in the second. Asked again at once, it was read hundreds of thousands of times.
        bestBlockReads.get() should ((be >= 2).and(be <= 15))

        best = Some(parentBlock)
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]

        coordinator ! StopMining // B-279: pauses; the test ends the actor itself
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      // B-424: node B mined block 1 on genesis while it imported a checkpoint. The sync controller imports one inside
      // its start, and answers nothing until it is done.
      "does not mine while the sync controller does not answer, nor while the node syncs" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"SyncingWaits-${System.nanoTime()}"
        val probe: TestProbe = TestProbe()
        val testMiner = new InstantMiner(blockCreator, sync.ref, ethMiningService)
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] =
          spawnWaiting(coordinatorName, testMiner)
        probe.watch(coordinator.ref.toClassic)

        (() => blockchainReader.getBestBlock).expects().returns(Some(origin)).anyNumberOfTimes()
        setBlockForMining(origin)
        syncStatus = None
        coordinator ! SetMiningMode(RecurrentMining)

        sync.expectNoMessage(600.millis)
        // node B's block 1 on genesis: no turn is given while the controller is silent
        testMiner.turns.get() shouldBe 0
        statusAsks.get() should be >= 2

        syncStatus = Some(SyncProtocol.Status.Syncing(0, SyncProtocol.Status.Progress(0, 1000), None))
        val asksBefore: Int = statusAsks.get()
        sync.expectNoMessage(600.millis)
        statusAsks.get() should be > asksBefore
        testMiner.turns.get() shouldBe 0

        // no peer is higher than this node: a lone miner mines, as go-ethereum's does
        syncStatus = Some(SyncProtocol.Status.NotSyncing)
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]

        coordinator ! StopMining // B-279: pauses; the test ends the actor itself
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      "does not mine on a best block whose state the node does not hold" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"NoStateWaits-${System.nanoTime()}"
        val probe: TestProbe = TestProbe()
        val testMiner = new InstantMiner(blockCreator, sync.ref, ethMiningService)
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] =
          spawnWaiting(coordinatorName, testMiner)
        probe.watch(coordinator.ref.toClassic)

        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()
        setBlockForMining(parentBlock)
        stateHeld = false
        coordinator ! SetMiningMode(RecurrentMining)

        sync.expectNoMessage(600.millis)
        testMiner.turns.get() shouldBe 0

        stateHeld = true
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]

        coordinator ! StopMining // B-279: pauses; the test ends the actor itself
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      // go-ethereum's miner stops listening to the downloader after its first DoneEvent: a peer that announces a block
      // it never sends must not stop this node's mining.
      "asks whether the node syncs only until the sync has once reached the head" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"SyncedOnce-${System.nanoTime()}"
        val probe: TestProbe = TestProbe()
        val testMiner = new InstantMiner(blockCreator, sync.ref, ethMiningService)
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] =
          spawnWaiting(coordinatorName, testMiner)
        probe.watch(coordinator.ref.toClassic)

        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()
        setBlockForMining(parentBlock)
        coordinator ! SetMiningMode(RecurrentMining)

        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]
        syncStatus = Some(SyncProtocol.Status.Syncing(0, SyncProtocol.Status.Progress(0, 1000), None))
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]
        statusAsks.get() shouldBe 1

        coordinator ! StopMining // B-279: pauses; the test ends the actor itself
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      // B-648: core-geth's miner refuses to mine without an etherbase
      "does not mine while no etherbase is chosen, and mines once one is (B-648)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"NoEtherbaseWaits-${System.nanoTime()}"
        val testMiner = new InstantMiner(blockCreator, sync.ref, ethMiningService)
        etherbaseChosen = None
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] =
          spawnWaiting(coordinatorName, testMiner)

        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()
        setBlockForMining(parentBlock)
        coordinator ! SetMiningMode(RecurrentMining)

        sync.expectNoMessage(600.millis)
        testMiner.turns.get() shouldBe 0

        etherbaseChosen = Some(miningConfig.coinbase)
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]

        coordinator ! StopMining
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      // B-626: a round that finds no template waits for a turn, and is not asked again at once (B-424's spin)
      "waits for a turn, without spinning, when a round finds no template (B-626)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"NoTemplateWaits-${System.nanoTime()}"
        val rounds = new AtomicInteger(0)
        val noTemplate: Miner = new Miner:
          def processMining(bestBlock: Block)(implicit
              blockchainConfig: BlockchainConfig
          ): Future[CoordinatorProtocol] =
            rounds.incrementAndGet()
            Future.successful(NoTemplate("the head is still being moved"))
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] =
          spawnWaiting(coordinatorName, noTemplate)

        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()
        coordinator ! SetMiningMode(RecurrentMining)

        sync.expectNoMessage(1.second)
        // one round every 100 ms: about ten in the second, not thousands
        rounds.get() should ((be >= 2).and(be <= 15))

        coordinator ! StopMining
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      // B-428: a build that failed was retried at once, so one that fails every time spun and logged an ERROR per turn
      "the error backoff doubles from its base up to its cap, for any count (B-428)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in {
        val base = 100.millis
        val max = 1.second
        PoWMiningCoordinator.errorRetryDelay(0, base, max) shouldBe 100.millis
        PoWMiningCoordinator.errorRetryDelay(1, base, max) shouldBe 100.millis
        PoWMiningCoordinator.errorRetryDelay(2, base, max) shouldBe 200.millis
        PoWMiningCoordinator.errorRetryDelay(3, base, max) shouldBe 400.millis
        PoWMiningCoordinator.errorRetryDelay(4, base, max) shouldBe 800.millis
        PoWMiningCoordinator.errorRetryDelay(5, base, max) shouldBe 1.second
        PoWMiningCoordinator.errorRetryDelay(64, base, max) shouldBe 1.second
        PoWMiningCoordinator.errorRetryDelay(Int.MaxValue, base, max) shouldBe 1.second
        PoWMiningCoordinator.errorRetryDelay(Int.MaxValue, 1.day, 7.days) shouldBe 7.days
        // a cap below the base: the cap
        PoWMiningCoordinator.errorRetryDelay(1, 2.seconds, 1.second) shouldBe 1.second
        PoWMiningCoordinator.ErrorRetryDelay should be <= PoWMiningCoordinator.MaxErrorRetryDelay
      }

      "backs off after failed rounds, and starts the count again after a round that did not fail (B-428)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"FailedRoundsBackOff-${System.nanoTime()}"
        val failed: scala.util.Try[CoordinatorProtocol] = scala.util.Success(MiningFailed("the build failed"))
        // five failures (waits 50, 100, 200, 400, 400 ms: capped), a found block, then a failure (50 ms again); the round
        // after it never ends, so no further failure is logged
        val script: Vector[scala.util.Try[CoordinatorProtocol]] =
          Vector.fill(5)(failed) ++ Vector(scala.util.Success(MiningSuccessful), failed)
        val scripted = new ScriptedMiner(script)
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] = testKit.spawn(
          PoWMiningCoordinator(
            sync.ref,
            ethMiningService,
            blockCreator,
            blockchainReader,
            this,
            work = templateWork,
            etherbase = () => etherbaseChosen,
            minerOpt = Some(scripted),
            errorRetryDelay = 50.millis,
            maxErrorRetryDelay = 400.millis
          ),
          coordinatorName
        )
        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()

        val captured = new FailedRoundLog
        LoggingTestKit
          .custom(captured.take)
          .withOccurrences(6)
          .expect {
            coordinator ! SetMiningMode(RecurrentMining)
          }
        import scala.jdk.CollectionConverters.*
        val warned: List[String] = captured.messages
        warned.map(m => m.substring(m.indexOf('(') + 1, m.indexOf(" in a row"))) shouldBe
          List("1", "2", "3", "4", "5", "1")
        warned.map(m => m.substring(m.lastIndexOf("Next round in ") + 14)) shouldBe
          List(
            "50 milliseconds",
            "100 milliseconds",
            "200 milliseconds",
            "400 milliseconds",
            "400 milliseconds",
            "50 milliseconds"
          )

        // a timer never fires early: each round after a failure began at least its wait after the failed one
        val starts: Vector[Long] = scripted.startedAt.asScala.toVector.map(_.longValue).take(script.size)
        starts.size shouldBe script.size
        val waits: Vector[Long] = starts.zip(starts.tail).map((a, b) => (b - a) / 1_000_000L)
        waits.zip(List(50L, 100L, 200L, 400L, 400L)).foreach((waited, atLeast) => waited should be >= atLeast)

        coordinator ! StopMining
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      "starts the next round at once after a nonce search that found nothing (B-428)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"UnsuccessfulAtOnce-${System.nanoTime()}"
        val scripted = new ScriptedMiner(Vector.empty, otherwise = Some(MiningUnsuccessful))
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] = testKit.spawn(
          PoWMiningCoordinator(
            sync.ref,
            ethMiningService,
            blockCreator,
            blockchainReader,
            this,
            work = templateWork,
            etherbase = () => etherbaseChosen,
            minerOpt = Some(scripted),
            // a backoff this long would allow one round in the test's time: many rounds mean none was applied
            errorRetryDelay = 1.minute,
            notReadyRetryDelay = 1.minute
          ),
          coordinatorName
        )
        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()

        coordinator ! SetMiningMode(RecurrentMining)
        eventually(scripted.startedAt.size should be >= 20)

        coordinator ! StopMining
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      "backs off after a round whose future failed, and logs the throwable with its trace (B-428, forge)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"FailedFuture-${System.nanoTime()}"
        val boom = new IllegalStateException("the round blew up")
        // the failed round, then one more that fails the same way, then a round that never ends
        val scripted = new ScriptedMiner(Vector(scala.util.Failure(boom), scala.util.Failure(boom)))
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] = testKit.spawn(
          PoWMiningCoordinator(
            sync.ref,
            ethMiningService,
            blockCreator,
            blockchainReader,
            this,
            work = templateWork,
            etherbase = () => etherbaseChosen,
            minerOpt = Some(scripted),
            errorRetryDelay = 200.millis,
            maxErrorRetryDelay = 1.second
          ),
          coordinatorName
        )
        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()

        val captured = new FailedRoundLog
        LoggingTestKit
          .custom(captured.take)
          .withOccurrences(2)
          .expect {
            coordinator ! SetMiningMode(RecurrentMining)
          }
        captured.events.map(_.throwable) shouldBe List(Some(boom), Some(boom))
        captured.messages.map(m => m.substring(m.lastIndexOf("Next round in ") + 14)) shouldBe
          List("200 milliseconds", "400 milliseconds")
        import scala.jdk.CollectionConverters.*
        // the two failed rounds and the one that never ends, which starts 400 ms after the second failed
        eventually(scripted.startedAt.size shouldBe 3)
        val starts: Vector[Long] = scripted.startedAt.asScala.toVector.map(_.longValue)
        (starts(1) - starts(0)) / 1_000_000L should be >= 200L
        (starts(2) - starts(1)) / 1_000_000L should be >= 400L

        coordinator ! StopMining
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      // forge (B-428): on-demand mining had no case for a round's end, so a round that ran across a switch to it was a
      // MatchError that stopped the coordinator
      "a round that ends after a switch to on-demand mining does not stop the coordinator (B-428, forge)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"OnDemandMidRound-${System.nanoTime()}"
        val gated = new GatedMiner
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] = testKit.spawn(
          PoWMiningCoordinator(
            sync.ref,
            ethMiningService,
            blockCreator,
            blockchainReader,
            this,
            work = templateWork,
            etherbase = () => etherbaseChosen,
            minerOpt = Some(gated)
          ),
          coordinatorName
        )
        val probe: TestProbe = TestProbe()
        probe.watch(coordinator.ref.toClassic)
        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()

        coordinator ! SetMiningMode(RecurrentMining)
        val first: Promise[CoordinatorProtocol] = gated.started.poll(10, java.util.concurrent.TimeUnit.SECONDS)
        first should not be null
        coordinator ! SetMiningMode(OnDemandMining) // mid-round
        first.success(MiningUnsuccessful) // the round ends under on-demand mining
        probe.expectNoMessage(500.millis) // not terminated
        // still alive and its state consistent: a switch back begins exactly one new round at once
        coordinator ! SetMiningMode(RecurrentMining)
        val second: Promise[CoordinatorProtocol] = gated.started.poll(10, java.util.concurrent.TimeUnit.SECONDS)
        second should not be null
        gated.maxRunning.get shouldBe 1
        second.success(MiningFailed("ends under on-demand mining too"))
        coordinator ! SetMiningMode(OnDemandMining)
        probe.expectNoMessage(300.millis)
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      "a round whose template cannot be had is a failed round, not one that found no nonce (B-428)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"FailedBuild-${System.nanoTime()}"
        val miner = new com.chipprbots.ethereum.consensus.pow.miners.EthashMiner(
          new com.chipprbots.ethereum.consensus.pow.miners.EthashDAGManager(blockCreator),
          blockCreator,
          sync.ref,
          ethMiningService,
          () => IO.raiseError(new IllegalStateException("state fault")),
          () => Some(miningConfig.coinbase)
        )(using IORuntime.global)
        scala.concurrent.Await.result(miner.processMining(parentBlock), 10.seconds) match
          case MiningFailed(why) => why should include("state fault")
          case other             => fail(s"expected MiningFailed, got $other")
        sync.expectNoMessage(200.millis)

      // B-626: the built-in miner seals the pending source's template, and only one made for the etherbase
      "seal only a template for the etherbase, and say why there is none (B-626)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"SealsTemplate-${System.nanoTime()}"
        val etherbase: Address = miningConfig.coinbase
        def minerOver(template: Either[String, Block]): com.chipprbots.ethereum.consensus.pow.miners.EthashMiner =
          new com.chipprbots.ethereum.consensus.pow.miners.EthashMiner(
            new com.chipprbots.ethereum.consensus.pow.miners.EthashDAGManager(blockCreator),
            blockCreator,
            sync.ref,
            ethMiningService,
            () => IO.pure(template.map(block => PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))),
            () => Some(etherbase)
          )(using IORuntime.global)
        def round(template: Either[String, Block]): CoordinatorProtocol =
          scala.concurrent.Await.result(minerOver(template).processMining(parentBlock), 10.seconds)

        round(Left("the node is syncing")) shouldBe NoTemplate("the node is syncing")
        val forAnother: Block = parentBlock.copy(header = parentBlock.header.copy(beneficiary = Address(0x99).bytes))
        round(Right(forAnother)) shouldBe a[NoTemplate]
        // nothing was sealed, so nothing was handed to the sync controller
        sync.expectNoMessage(200.millis)

        com.chipprbots.ethereum.consensus.pow.miners.EthashMiner.sealable(forAnother, None) shouldBe
          Some(com.chipprbots.ethereum.consensus.pow.miners.EthashMiner.NoEtherbase)
        val forIt: Block = parentBlock.copy(header = parentBlock.header.copy(beneficiary = etherbase.bytes))
        com.chipprbots.ethereum.consensus.pow.miners.EthashMiner.sealable(forIt, Some(etherbase)) shouldBe None
        // B-739: the zero address is no etherbase, even a configured one and a template that pays it (core-geth:
        // "Refusing to mine without etherbase"): its reward would be paid to no one
        val forZero: Block = parentBlock.copy(header = parentBlock.header.copy(beneficiary = Address(0).bytes))
        com.chipprbots.ethereum.consensus.pow.miners.EthashMiner.sealable(forZero, Some(Address(0))) shouldBe
          Some(com.chipprbots.ethereum.consensus.pow.miners.EthashMiner.NoEtherbase)

      "runs one round at a time when a stop and a start come during a round (B-279, forge)" taggedAs (
        UnitTest,
        ConsensusTest
      ) in new TestSetup:
        override def coordinatorName: String = s"OneRound-${System.nanoTime()}"
        val gated = new GatedMiner
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] = testKit.spawn(
          PoWMiningCoordinator(
            sync.ref,
            ethMiningService,
            blockCreator,
            blockchainReader,
            this,
            work = templateWork,
            etherbase = () => etherbaseChosen,
            minerOpt = Some(gated)
          ),
          coordinatorName
        )
        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()

        coordinator ! SetMiningMode(RecurrentMining)
        val first: Promise[CoordinatorProtocol] = gated.started.poll(10, java.util.concurrent.TimeUnit.SECONDS)
        first should not be null
        coordinator ! StopMining
        coordinator ! SetMiningMode(RecurrentMining) // resumes while the first round still runs
        coordinator ! SetMiningMode(RecurrentMining) // and a second start
        first.success(MiningUnsuccessful) // the round across the stop ends: exactly one next round starts
        val second: Promise[CoordinatorProtocol] = gated.started.poll(10, java.util.concurrent.TimeUnit.SECONDS)
        second should not be null
        second.success(MiningUnsuccessful)
        val third: Promise[CoordinatorProtocol] = gated.started.poll(10, java.util.concurrent.TimeUnit.SECONDS)
        third should not be null
        gated.maxRunning.get shouldBe 1
        third.success(MiningUnsuccessful)
        testKit.stop(coordinator, Timeouts.veryLongTimeout)

      "StopMining pauses PoWMinerCoordinator, and a start resumes mining (B-279)" taggedAs (
        UnitTest,
        ConsensusTest,
        SlowTest
      ) in new TestSetup:
        override def coordinatorName: String = s"StoppingMining-${System.nanoTime()}"
        val probe: TestProbe = TestProbe()
        val testMiner = new InstantMiner(blockCreator, sync.ref, ethMiningService)
        override val coordinator: org.apache.pekko.actor.typed.ActorRef[CoordinatorProtocol] = testKit.spawn(
          PoWMiningCoordinator(
            sync.ref,
            ethMiningService,
            blockCreator,
            blockchainReader,
            this,
            work = templateWork,
            etherbase = () => etherbaseChosen,
            minerOpt = Some(testMiner)
          ),
          coordinatorName
        )
        probe.watch(coordinator.ref.toClassic)

        (() => blockchainReader.getBestBlock).expects().returns(Some(parentBlock)).anyNumberOfTimes()
        setBlockForMining(parentBlock)
        coordinator ! SetMiningMode(RecurrentMining)
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]
        coordinator ! StopMining
        // Not terminated: a stopped coordinator left every later miner_start messaging a dead actor.
        probe.expectNoMessage(500.millis)
        sync.receiveWhile(500.millis) { case m => m } // drop a block mined before the stop was handled
        coordinator ! SetMiningMode(RecurrentMining)
        sync.expectMsgType[SyncController.WrappedSyncProtocol](Timeouts.veryLongTimeout).msg shouldBe a[MinedBlock]
        testKit.stop(coordinator, Timeouts.veryLongTimeout)
    }
  }

  /** Miner that bypasses Ethash DAG generation for fast, reliable testing. Immediately returns a successful mining
    * result without loading the ~1GB DAG file.
    */
  /** A miner whose rounds end only when the test says so, counting how many run at once (B-279). */
  private class GatedMiner extends Miner:
    val started = new java.util.concurrent.LinkedBlockingQueue[scala.concurrent.Promise[CoordinatorProtocol]]()
    private val running = new AtomicInteger(0)
    val maxRunning = new AtomicInteger(0)

    def processMining(
        bestBlock: Block
    )(implicit blockchainConfig: BlockchainConfig): Future[CoordinatorProtocol] =
      val now = running.incrementAndGet()
      maxRunning.accumulateAndGet(now, math.max)
      val done = scala.concurrent.Promise[CoordinatorProtocol]()
      started.put(done)
      done.future.map { r =>
        running.decrementAndGet()
        r
      }(using scala.concurrent.ExecutionContext.parasitic)

  /** The coordinator's failed-round WARNs, each taken once (B-428): a set keyed by the event, so a predicate that ran
    * twice for one event would not count it twice.
    */
  private class FailedRoundLog:
    private val seen = scala.collection.mutable.LinkedHashSet.empty[org.apache.pekko.actor.testkit.typed.LoggingEvent]

    def take(event: org.apache.pekko.actor.testkit.typed.LoggingEvent): Boolean =
      val failedRound = event.message.startsWith("Mining round failed")
      if failedRound then seen.synchronized(seen += event)
      failedRound

    def events: List[org.apache.pekko.actor.testkit.typed.LoggingEvent] = seen.synchronized(seen.toList)
    def messages: List[String] = events.map(_.message)

  /** A miner whose rounds end with `script`'s results in turn (a Failure: the round's future fails), then with
    * `otherwise` (None: a round that never ends), recording when each began (B-428).
    */
  private class ScriptedMiner(
      script: Vector[scala.util.Try[CoordinatorProtocol]],
      otherwise: Option[CoordinatorProtocol] = None
  ) extends Miner:
    val startedAt = new java.util.concurrent.ConcurrentLinkedQueue[java.lang.Long]()
    private val rounds = new AtomicInteger(0)

    def processMining(
        bestBlock: Block
    )(implicit blockchainConfig: BlockchainConfig): Future[CoordinatorProtocol] =
      startedAt.add(System.nanoTime())
      script
        .lift(rounds.getAndIncrement())
        .orElse(otherwise.map(scala.util.Success(_)))
        .fold(Future.never)(Future.fromTry)

  private class InstantMiner(
      blockCreator: PoWBlockCreator,
      syncController: ActorRef,
      ethMiningService: EthMiningService
  )(implicit runtime: IORuntime)
      extends Miner:
    // How many turns the coordinator gave this miner: a turn is given before the block is built, which takes seconds.
    val turns = new AtomicInteger(0)

    def processMining(
        bestBlock: Block
    )(implicit blockchainConfig: BlockchainConfig): Future[CoordinatorProtocol] =
      turns.incrementAndGet()
      blockCreator
        .getBlockForMining(bestBlock)
        .map { case PendingBlockAndState(PendingBlock(block, _), _) =>
          val fakeResult = MinerProtocol.MiningSuccessful(
            1,
            ByteString(new Array[Byte](32)),
            ByteString(new Array[Byte](8))
          )
          submitHashRate(ethMiningService, 1L, fakeResult)
          handleMiningResult(fakeResult, syncController, block)
        }
        .unsafeToFuture()

  class TestSetup extends MinerSpecSetup:
    def coordinatorName: String = "DefaultCoordinator"

    // Override classicSystem to use the ScalaTestWithActorTestKit's actor system (converted to classic)
    // This prevents actor system conflicts between the test kit and MinerSpecSetup.
    implicit override def classicSystem: ClassicSystem = PoWMiningCoordinatorSpec.this.system.toClassic

    // Implement abstract mock members - created in test class with MockFactory context
    override lazy val mockBlockchainReader: BlockchainReader = mock[BlockchainReader]
    override lazy val mockBlockchain: BlockchainImpl = mock[BlockchainImpl]
    override lazy val mockBlockCreator: PoWBlockCreator = mock[PoWBlockCreator]
    override lazy val mockBlockGenerator: PoWBlockGenerator = mock[PoWBlockGenerator]
    override lazy val mockEthMiningService: EthMiningService = mock[EthMiningService]
    override lazy val mockEvmCodeStorage: EvmCodeStorage = mock[EvmCodeStorage]
    // A world asks its storage for the account trie's view of it: a hash-keyed store answers with itself.
    override lazy val mockMptStorage: MptStorage =
      val storage = mock[MptStorage]
      storage.forOwner.expects(*).anyNumberOfTimes().returning(storage)
      storage

    override lazy val mining: PoWMining = buildPoWConsensus().withBlockGenerator(blockGenerator)

    val parentBlockNumber: Int = 23499
    override val origin: Block = Block(
      Fixtures.Blocks.Genesis.header.copy(
        difficulty = Difficulty(UInt256(Hex.decode("0400")).toBigInt),
        number = BlockNumber(0),
        gasUsed = GasAmount.Zero,
        unixTimestamp = Timestamp(0)
      ),
      Fixtures.Blocks.ValidBlock.body
    )

    val parentBlock: Block = origin.copy(header = origin.header.copy(number = BlockNumber(parentBlockNumber)))

    val getTransactionFromPoolTimeout: FiniteDuration = 5.seconds

    val coinbaseProvider = new CoinbaseProvider(miningConfig.coinbase)

    override lazy val blockCreator = new PoWBlockCreator(
      pendingTransactionsManager = pendingTransactionsManager.ref.toTyped[PendingTransactionsManager.Command],
      getTransactionFromPoolTimeout = getTransactionFromPoolTimeout,
      mining = mining,
      ommersPool = ommersPool.ref.toTyped[com.chipprbots.ethereum.ommers.OmmersPool.Command],
      coinbaseProvider = coinbaseProvider,
      system = classicSystem
    )

    // B-626: the template the built-in miner seals (the pending source's `work`); none here: the tests that mine hand the
    // coordinator a miner of their own
    def templateWork: () => IO[Either[String, PendingBlockAndState]] = () => IO.pure(Left("no template in this test"))
    // B-648: the etherbase an operator chose; None: the miner does not mine
    @volatile var etherbaseChosen: Option[Address] = Some(miningConfig.coinbase)

    val coordinator: typed.ActorRef[CoordinatorProtocol] = testKit.spawn(
      PoWMiningCoordinator(
        sync.ref,
        ethMiningService,
        blockCreator,
        blockchainReader,
        this,
        work = templateWork,
        etherbase = () => etherbaseChosen
      ),
      coordinatorName
    )

    // Implement abstract expectation methods
    // NOTE: Use anyNumberOfTimes() because some tests may crash before actually mining
    override def setBlockForMiningExpectation(
        parentBlock: Block,
        block: Block,
        fakeWorld: InMemoryWorldStateProxy
    ): CallHandler6[Block, Seq[SignedTransaction], Address, Seq[BlockHeader], Option[
      InMemoryWorldStateProxy
    ], BlockchainConfig, PendingBlockAndState] =
      (blockGenerator
        .generateBlock(
          _: Block,
          _: Seq[SignedTransaction],
          _: Address,
          _: Seq[BlockHeader],
          _: Option[InMemoryWorldStateProxy]
        )(using _: BlockchainConfig))
        .expects(parentBlock, Nil, miningConfig.coinbase, Nil, None, *)
        .returning(PendingBlockAndState(PendingBlock(block, Nil), fakeWorld))
        .anyNumberOfTimes()

    override def blockCreatorBehaviourExpectation(
        parentBlock: Block,
        withTransactions: Boolean,
        resultBlock: Block,
        fakeWorld: InMemoryWorldStateProxy
    ): CallHandler4[Block, Boolean, Option[InMemoryWorldStateProxy], BlockchainConfig, IO[PendingBlockAndState]] =
      (mockBlockCreator
        .getBlockForMining(_: Block, _: Boolean, _: Option[InMemoryWorldStateProxy])(using _: BlockchainConfig))
        .expects(parentBlock, withTransactions, *, *)
        .returning(IO.pure(PendingBlockAndState(PendingBlock(resultBlock, Nil), fakeWorld)))

    override def blockCreatorBehaviourExpectingInitialWorldExpectation(
        parentBlock: Block,
        withTransactions: Boolean,
        resultBlock: Block,
        fakeWorld: InMemoryWorldStateProxy
    ): CallHandler4[Block, Boolean, Option[InMemoryWorldStateProxy], BlockchainConfig, IO[PendingBlockAndState]] =
      (mockBlockCreator
        .getBlockForMining(_: Block, _: Boolean, _: Option[InMemoryWorldStateProxy])(using _: BlockchainConfig))
        .expects(where { (parent: Block, withTxs: Boolean, _: Option[InMemoryWorldStateProxy], _: BlockchainConfig) =>
          parent == parentBlock && withTxs == withTransactions
        })
        .returning(IO.pure(PendingBlockAndState(PendingBlock(resultBlock, Nil), fakeWorld)))

    override def setupMiningServiceExpectation(): Unit =
      ethMiningService.submitHashRate
        .expects(*)
        .returns(IO.pure(Right(SubmitHashRateResponse(true))))
        .anyNumberOfTimes()

    // Allow mining service calls to happen 0 or more times since not all tests actually mine
    ethMiningService.submitHashRate
      .expects(*)
      .returns(IO.pure(Right(SubmitHashRateResponse(true))))
      .anyNumberOfTimes()

    ommersPool.setAutoPilot { (_: ActorRef, msg: Any) =>
      msg match
        case OmmersPool.GetOmmers(_, replyTo) => replyTo ! OmmersPool.Ommers(Nil)
        case _                                => ()
      TestActor.KeepRunning
    }

    pendingTransactionsManager.setAutoPilot { (sender: ActorRef, _: Any) =>
      sender ! PendingTransactionsManager.PendingTransactionsResponse(Nil)
      TestActor.KeepRunning
    }

    // B-424: before it mines, the coordinator asks the sync controller whether the node syncs. The probe answers with
    // `syncStatus` (None: no answer, as while a checkpoint is imported) and counts the asks. The asks are kept out of the
    // probe's queue, so that the tests' expectations on it see the mined blocks only.
    @volatile var syncStatus: Option[SyncProtocol.Status] = Some(SyncProtocol.Status.SyncDone)
    val statusAsks = new AtomicInteger(0)
    sync.setAutoPilot { (_: ActorRef, msg: Any) =>
      msg match
        case SyncController.WrappedSyncProtocol(SyncProtocol.GetStatus(replyTo)) =>
          statusAsks.incrementAndGet()
          syncStatus.foreach(replyTo ! _)
        case _ => ()
      TestActor.KeepRunning
    }
    sync.ignoreMsg { case SyncController.WrappedSyncProtocol(_: SyncProtocol.GetStatus) => true }

    // Whether the node holds the state of its best block.
    @volatile var stateHeld: Boolean = true
    blockchainReader.holdsStateOf.expects(*).onCall((_: BlockHeader) => stateHeld).anyNumberOfTimes()

    /** A coordinator that waits 100 ms for a turn it cannot take, and as long for the sync controller's answer. */
    def spawnWaiting(name: String, miner: Miner): typed.ActorRef[CoordinatorProtocol] =
      testKit.spawn(
        PoWMiningCoordinator(
          sync.ref,
          ethMiningService,
          blockCreator,
          blockchainReader,
          this,
          work = templateWork,
          etherbase = () => etherbaseChosen,
          minerOpt = Some(miner),
          notReadyRetryDelay = 100.millis,
          syncStatusTimeout = 100.millis
        ),
        name
      )
