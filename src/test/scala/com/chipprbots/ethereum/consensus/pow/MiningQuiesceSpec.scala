package com.chipprbots.ethereum.consensus.pow

import java.util.concurrent.ConcurrentLinkedQueue

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.jdk.CollectionConverters.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.FenceSignal

/** Spec 023 S5b-2 (B-828, forge): the mining side of the fence. [[MiningQuiesce.quiesce]] runs only after the fence is
  * raised (the pending-source and import-sink refusals come first), records whether the miner was told to mine, stops
  * it, then stops the stratum server; [[MiningQuiesce.restore]] runs only after the fence is lowered, and starts again
  * only what ran. A fence retried records nothing new; a stratum server that cannot bind again is retried by the next
  * restore.
  */
class MiningQuiesceSpec extends AnyFlatSpec with Matchers:

  given IORuntime = IORuntime.global

  final private class Fixture(minerMining: Boolean, stratumServing: Boolean):
    val fence = new FenceSignal
    val calls = new ConcurrentLinkedQueue[String]()
    @volatile var mining: Boolean = minerMining
    @volatile var serving: Boolean = stratumServing
    @volatile var bindFails: Boolean = false

    val miner: MiningQuiesce.Miner = new MiningQuiesce.Miner:
      def started: Boolean = mining
      def stop(): Unit =
        calls.add("miner.stop"): Unit
        mining = false
      def start(): Unit =
        calls.add("miner.start"): Unit
        mining = true

    val stratum: MiningQuiesce.Stratum = new MiningQuiesce.Stratum:
      def running: Boolean = serving
      def stop(): Unit =
        calls.add("stratum.stop"): Unit
        serving = false
      def restart(): IO[Unit] = IO {
        calls.add("stratum.restart"): Unit
        if bindFails then throw new java.net.BindException("Address already in use")
        serving = true
      }

    val quiesce = new MiningQuiesce(fence, Some(miner), Some(stratum))

    def log: List[String] = calls.asScala.toList

  "MiningQuiesce" should "refuse to quiesce before the fence is raised, and stop nothing" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = true)
    an[IllegalStateException] should be thrownBy f.quiesce.quiesce().unsafeRunSync()
    f.log shouldBe Nil
    f.mining shouldBe true
    f.serving shouldBe true
  }

  it should "stop the miner, then the stratum server, and start both again after the unfence" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = true)
    f.fence.raise()
    f.quiesce.quiesce().unsafeRunSync() shouldBe MiningQuiesce.Quiesced(minerWasMining = true, stratumWasServing = true)
    f.log shouldBe List("miner.stop", "stratum.stop")

    // still fenced: nothing is started, a block sealed now would be refused
    an[IllegalStateException] should be thrownBy f.quiesce.restore().unsafeRunSync()
    f.log shouldBe List("miner.stop", "stratum.stop")

    f.fence.lower()
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = true, stratumStarted = true)
    f.log shouldBe List("miner.stop", "stratum.stop", "miner.start", "stratum.restart")
    f.mining shouldBe true
    f.serving shouldBe true
  }

  it should "start again only what ran at the fence" taggedAs UnitTest in {
    val f = new Fixture(minerMining = false, stratumServing = false)
    f.fence.raise()
    f.quiesce.quiesce().unsafeRunSync() shouldBe MiningQuiesce.Quiesced(
      minerWasMining = false,
      stratumWasServing = false
    )
    // the stop is sent whatever was recorded (a start sent just before the fence is stopped too); a stratum server that
    // is not bound is not stopped
    f.log shouldBe List("miner.stop")
    f.fence.lower()
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = false, stratumStarted = false)
    f.log shouldBe List("miner.stop")
    f.mining shouldBe false
  }

  it should "keep what the first try of a fence recorded when the fence is retried" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = true)
    f.fence.raise()
    f.quiesce.quiesce().unsafeRunSync()
    // the retry finds both stopped, by the first try: it must not record that they were not running
    f.quiesce.quiesce().unsafeRunSync() shouldBe MiningQuiesce.Quiesced(minerWasMining = true, stratumWasServing = true)
    f.fence.lower()
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = true, stratumStarted = true)
    // a second restore has nothing left to start
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = false, stratumStarted = false)
  }

  it should "fail the restore where the stratum server cannot bind, and bind it on the next restore" taggedAs UnitTest in {
    val f = new Fixture(minerMining = true, stratumServing = true)
    f.fence.raise()
    f.quiesce.quiesce().unsafeRunSync()
    f.fence.lower()
    f.bindFails = true
    a[java.net.BindException] should be thrownBy f.quiesce.restore().unsafeRunSync()
    f.mining shouldBe true // the miner was started before the bind was tried
    f.serving shouldBe false

    f.bindFails = false
    f.quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = false, stratumStarted = true)
    f.log shouldBe List("miner.stop", "stratum.stop", "miner.start", "stratum.restart", "stratum.restart")
    f.serving shouldBe true
  }

  it should "do nothing where the node has no miner and no stratum" taggedAs UnitTest in {
    val fence = new FenceSignal
    val quiesce = new MiningQuiesce(fence, None, None)
    fence.raise()
    quiesce.quiesce().unsafeRunSync() shouldBe MiningQuiesce.Quiesced(minerWasMining = false, stratumWasServing = false)
    fence.lower()
    quiesce.restore().unsafeRunSync() shouldBe MiningQuiesce.Restored(minerStarted = false, stratumStarted = false)
  }
