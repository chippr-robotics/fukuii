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

/** Spec 023 S5b-4 (B-824): the node's fence steps over the mechanisms they call, on a node with no Engine API, no state
  * recovery and no mining (each of those is its own spec: EngineApiListenerSpec, StateRecoveryQuiesceSpec,
  * MiningQuiesceSpec). The order is LifecycleControllerSpec's.
  */
class NodeFenceStepsSpec extends AnyFlatSpec with Matchers:

  private given IORuntime = IORuntime.global

  private class Fixture(exclusively: FiniteDuration => Option[Unit] = _ => Some(())):
    val fence = new FenceSignal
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
      clock = () => 1234L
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

  it should "not run a failed start again, and leave the ones after it for the retry" taggedAs UnitTest in {
    val f = new Fixture
    val ran = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    f.steps.defer("mining", () => throw new IllegalStateException("no DAG"))
    f.steps.defer("stratum", () => ran.add("stratum"): Unit)
    an[IllegalStateException] should be thrownBy f.steps.restoreProduction.unsafeRunSync()
    f.steps.deferredStarts shouldBe Seq("stratum")
    f.steps.restoreProduction.unsafeRunSync()
    ran.toArray.toList shouldBe List("stratum")
  }
