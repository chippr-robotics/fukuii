package com.chipprbots.ethereum.nodebuilder

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeoutException

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.pow.MiningQuiesce
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.ledger.ChainInsertLock
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.FenceSignal
import com.chipprbots.ethereum.utils.FencedWorkGate
import com.chipprbots.ethereum.utils.UnpausableWork

/** Spec 023 S5b-4 (B-824): the node's fence steps over the mechanisms they call, on a node with no Engine API, no state
  * recovery and no mining (each of those is its own spec: EngineApiListenerSpec, StateRecoveryQuiesceSpec,
  * MiningQuiesceSpec). The order is LifecycleControllerSpec's.
  */
class NodeFenceStepsSpec extends AnyFlatSpec with Matchers:

  private given IORuntime = IORuntime.global

  private class Fixture(
      exclusively: FiniteDuration => Option[Unit] = _ => Some(()),
      gate: FenceSignal => FencedWorkGate = _ => FencedWorkGate.never
  ):
    val fence = new FenceSignal
    val testImports: FencedWorkGate = gate(fence)
    val unpausable = new UnpausableWork
    val appState = new AppStateStorage(EphemDataSource())
    val asked = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val steps = new NodeFenceSteps(
      fence,
      new MiningQuiesce(fence, None, None),
      engineApi = None,
      clearEnginePayloads = () =>
        asked.add("payloads cleared"); 0
      ,
      stateRecovery = None,
      pause = _ => IO(asked.add("pause")).void,
      resume = _ => IO(asked.add("resume")).void,
      exclusively = exclusively,
      appState = appState,
      clock = () => 1234L,
      testImports = testImports,
      unpausable = unpausable
    )

  "the gates" should "raise the fence, and the unfence lower it after the payloads are cleared" taggedAs UnitTest in {
    val f = new Fixture
    f.steps.raiseGates.unsafeRunSync()
    f.fence.isFenced shouldBe true
    // idempotent: a fence retried raises it again
    f.steps.raiseGates.unsafeRunSync()
    f.fence.isFenced shouldBe true
    f.steps.liftGates.unsafeRunSync()
    f.fence.isFenced shouldBe false
    f.asked.toArray.toList shouldBe List("payloads cleared")
  }

  "the marker" should "be written with the clock, and removed, in the datadir" taggedAs UnitTest in {
    val f = new Fixture
    f.steps.writeMarker.unsafeRunSync()
    f.appState.fencedAt() shouldBe Some(1234L)
    f.steps.clearMarker.unsafeRunSync()
    f.appState.isFenced() shouldBe false
  }

  it should "be written back by an unfence's roll-back with the time of the fence it removed (vault nit)" taggedAs
    UnitTest in {
      var now = 1234L
      val f = new Fixture
      val steps = new NodeFenceSteps(
        f.fence,
        new MiningQuiesce(f.fence, None, None),
        engineApi = None,
        clearEnginePayloads = () => 0,
        stateRecovery = None,
        pause = _ => IO.unit,
        resume = _ => IO.unit,
        exclusively = _ => Some(()),
        appState = f.appState,
        clock = () => now
      )
      steps.writeMarker.unsafeRunSync()
      now = 9999L
      steps.clearMarker.unsafeRunSync()
      f.appState.isFenced() shouldBe false
      steps.rewriteMarker.unsafeRunSync()
      f.appState.fencedAt() shouldBe Some(1234L)
      // a fence of its own writes the time it is taken
      steps.writeMarker.unsafeRunSync()
      f.appState.fencedAt() shouldBe Some(9999L)
    }

  "the steps a node does not run" should "do nothing: no Engine API, no state recovery" taggedAs UnitTest in {
    val f = new Fixture
    Seq(
      f.steps.closeEngineApi(1.second),
      f.steps.refuseRecoveries,
      f.steps.drainRecoveries(1.second),
      f.steps.bindEngineApi,
      f.steps.reopenRecoveries
    ).foreach(_.unsafeRunSync())
    f.steps.busy.unsafeRunSync() shouldBe None
  }

  "busy" should "name the work a fence cannot pause while it runs, and nothing once it has ended (B-860)" taggedAs
    UnitTest in {
      val f = new Fixture()
      f.steps.busy.unsafeRunSync() shouldBe None
      f.unpausable.started(UnpausableWork.CheckpointImport)
      f.unpausable.started(UnpausableWork.RecoveryScan)
      val reason = f.steps.busy.unsafeRunSync().get
      reason should include(UnpausableWork.CheckpointImport)
      reason should include(UnpausableWork.RecoveryScan)
      reason should include("retry the fence")
      f.unpausable.ended(UnpausableWork.CheckpointImport)
      f.unpausable.ended(UnpausableWork.RecoveryScan)
      f.steps.busy.unsafeRunSync() shouldBe None
    }

  "the chain insert barrier" should "pass when the lock is free" taggedAs UnitTest in {
    val f = new Fixture(wait => ChainInsertLock.tryExclusive(wait)(()))
    f.steps.insertBarrier(1.second).unsafeRunSync()
  }

  it should "fail with a timeout while a block import holds the lock past the bound" taggedAs UnitTest in {
    val holding = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val importer = new Thread(() =>
      ChainInsertLock.shared {
        holding.countDown()
        release.await()
      }
    )
    importer.start()
    holding.await()
    try
      val f = new Fixture(wait => ChainInsertLock.tryExclusive(wait)(()))
      a[TimeoutException] should be thrownBy f.steps.insertBarrier(50.millis).unsafeRunSync()
    finally
      release.countDown()
      importer.join()
  }

  it should "wait for a test-mode import admitted before the fence, and time out while it runs on (B-876)" taggedAs
    UnitTest in {
      val barrierAt = new java.util.concurrent.atomic.AtomicInteger(-1)
      val f = new Fixture(
        _ =>
          barrierAt.set(0)
          Some(())
        ,
        fence => new FencedWorkGate(fence)
      )
      val program =
        for
          started <- cats.effect.Deferred[IO, Unit]
          release <- cats.effect.Deferred[IO, Unit]
          work <- f.testImports.guarded(())(started.complete(()) >> release.get).start
          _ <- started.get
          _ <- f.steps.raiseGates
          // the import runs on past the bound: the barrier is not tried
          timedOut <- f.steps.insertBarrier(50.millis).attempt
          _ <- IO(barrierAt.get shouldBe -1)
          barrier <- f.steps.insertBarrier(10.seconds).start
          _ <- release.complete(())
          _ <- barrier.joinWithNever
          _ <- work.joinWithNever
        yield timedOut
      program.unsafeRunSync().left.toOption.get shouldBe a[TimeoutException]
      barrierAt.get shouldBe 0
    }

  it should "not be cut by a cancel while the in-memory state cache is written (beacon N3)" taggedAs UnitTest in {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val written = new java.util.concurrent.atomic.AtomicBoolean(false)
    val f = new Fixture(_ =>
      entered.countDown()
      release.await()
      written.set(true)
      Some(())
    )
    val fiber = f.steps.insertBarrier(1.second).start.unsafeRunSync()
    entered.await()
    val cancelled = fiber.cancel.unsafeToFuture()
    release.countDown()
    scala.concurrent.Await.result(cancelled, 10.seconds)
    written.get() shouldBe true
  }

  "the deferred starts" should "run once each, after the fence is lowered, in the order deferred" taggedAs UnitTest in {
    val f = new Fixture
    val ran = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    f.steps.defer("mining", () => ran.add("mining"): Unit)
    f.steps.defer("stratum", () => ran.add("stratum"): Unit)
    f.steps.deferredStarts shouldBe Seq("mining", "stratum")
    // the miner's restore refuses while the fence is up, and nothing starts
    f.fence.raise()
    an[IllegalStateException] should be thrownBy f.steps.restoreProduction.unsafeRunSync()
    ran.isEmpty shouldBe true
    f.fence.lower()
    f.steps.restoreProduction.unsafeRunSync()
    f.steps.restoreProduction.unsafeRunSync()
    ran.toArray.toList shouldBe List("mining", "stratum")
    f.steps.deferredStarts shouldBe Nil
  }

  it should "keep a failed start, and the ones after it, for the retry, which runs it again (forge W2)" taggedAs
    UnitTest in {
      val f = new Fixture
      val ran = new java.util.concurrent.ConcurrentLinkedQueue[String]()
      val binds = new java.util.concurrent.atomic.AtomicInteger(0)
      // the stratum start fails its first bind, as a port still taken would
      f.steps.defer(
        "stratum",
        () =>
          if binds.incrementAndGet() == 1 then throw new IllegalStateException("port taken")
          else ran.add("stratum"): Unit
      )
      f.steps.defer("mining", () => ran.add("mining"): Unit)
      an[IllegalStateException] should be thrownBy f.steps.restoreProduction.unsafeRunSync()
      f.steps.deferredStarts shouldBe Seq("stratum", "mining")
      ran.isEmpty shouldBe true
      f.steps.restoreProduction.unsafeRunSync()
      ran.toArray.toList shouldBe List("stratum", "mining")
      f.steps.deferredStarts shouldBe Nil
      binds.get() shouldBe 2
    }
