package com.chipprbots.ethereum.blockchain.sync

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.Promise
import scala.concurrent.duration.*

import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.db.storage.history.*
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 T297 (C9 d5; V-B6), the owner's half: the maintenance runs only once the downloader has acknowledged the
  * intent, a downloader that ends ends the wait (the death-watch), a timeout asks again through whichever downloader is
  * alive (a reroute, bounded), and a stop leaves no step to run. `none` owes nothing and starts nothing.
  */
class HistoryPruneRunnerSpec extends AnyFlatSpec with Matchers with Eventually:

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(20, Seconds), interval = Span(10, Millis))

  private val Small = HistoryPruner.Limits(maxBlocks = 3, maxVisited = 4)
  private val Fast = HistoryMaintenance.Pace(batchPause = 1.milli, poll = 5.millis)

  private class Node extends HistoryExpiryNode("sepolia"):
    val blocks: Vector[SeededBlock] = seed(15)
    cutoffAt(blocks(8), BigInt(8) + HistoryPruner.ImmutabilityThreshold)

    def maintenance(): HistoryMaintenance =
      new HistoryMaintenance(
        new HistoryPruner(stores, lock, Small),
        new HistoryCompaction(appState, new RecordingDataSource),
        new TxIndexWindow(stores, () => appState.txIndexWindow, lock),
        appState,
        HistorySettings(BigInt(0), 1.milli),
        Fast
      )

    def bodiesBelow: Int = blocks.slice(1, 8).count(hasBody)
    def pruned: Boolean = bodiesBelow == 0 && appState.getHistoryCompactionPending().isEmpty

  behavior of "the history maintenance runner"

  it should "delete nothing before the downloader acknowledges the intent, and prune after" taggedAs UnitTest in new Node:
    val answer: Promise[Unit] = Promise[Unit]()
    val asked = new AtomicInteger(0)
    val runner = new HistoryPruneRunner(
      maintenance(),
      () =>
        asked.incrementAndGet()
        Some(answer.future)
    )
    runner.start()
    eventually(asked.get() should be >= 1) // the intent is written, and the runner waits for the answer
    appState.getHistoryPruneCursor() shouldBe Some(BigInt(1))
    bodiesBelow shouldBe 7 // nothing was deleted
    answer.success(())
    eventually(pruned shouldBe true)
    appState.getHistoryEarliestHash() shouldBe Some(blocks(8).hash)
    runner.stop()

  it should "begin nothing before the run before it has ended, however that ends (B-1341)" taggedAs UnitTest in new Node:
    Seq[Promise[Unit] => Unit](_.success(()), _.failure(new IllegalStateException("the last batch"))).foreach { ends =>
      val node = new Node {}
      val before = Promise[Unit]()
      val asked = new AtomicInteger(0)
      val runner = new HistoryPruneRunner(
        node.maintenance(),
        () =>
          asked.incrementAndGet()
          None
      )
      runner.start(after = before.future)
      // a bounded wait in real time: the intent would be written within it
      new java.util.concurrent.CountDownLatch(1).await(200, java.util.concurrent.TimeUnit.MILLISECONDS)
      node.appState.getHistoryPruneCursor() shouldBe None
      asked.get() shouldBe 0
      ends(before)
      eventually(node.pruned shouldBe true)
      runner.stop()
    }

  it should "end the wait when the downloader ends: the death-watch" taggedAs UnitTest in new Node:
    val ack = new DownloaderAck
    val asked = new AtomicInteger(0)
    ack.attach { () =>
      asked.incrementAndGet()
      Promise[Unit]().future // a downloader that never answers
    }
    val runner = new HistoryPruneRunner(maintenance(), () => ack.acknowledge())
    runner.start()
    eventually(asked.get() should be >= 1)
    bodiesBelow shouldBe 7
    ack.ended()
    eventually(pruned shouldBe true)
    runner.stop()

  it should "ask again through the downloader alive then when one does not answer in time, and go on" taggedAs UnitTest in new Node:
    val asked = new AtomicInteger(0)
    val runner = new HistoryPruneRunner(
      maintenance(),
      () =>
        // the first two do not answer; the third finds no downloader alive any more: nothing to wait for
        if asked.incrementAndGet() < 3 then Some(Promise[Unit]().future) else None,
      ackTimeout = 30.millis,
      ackAttempts = 3
    )
    runner.start()
    eventually(pruned shouldBe true)
    asked.get() shouldBe 3
    runner.stop()

  it should "give up after its attempts, with nothing deleted: the retry is bounded" taggedAs UnitTest in new Node:
    val asked = new AtomicInteger(0)
    val runner = new HistoryPruneRunner(
      maintenance(),
      () =>
        asked.incrementAndGet()
        Some(Promise[Unit]().future)
      ,
      ackTimeout = 20.millis,
      ackAttempts = 3
    )
    val before = HistoryPruneRunner.running
    runner.start()
    eventually(asked.get() shouldBe 3)
    eventually(HistoryPruneRunner.running shouldBe before)
    asked.get() shouldBe 3
    bodiesBelow shouldBe 7
    appState.getHistoryPruneCursor() shouldBe Some(BigInt(1)) // the intent stays: the next start resumes it

  it should "run no step after it is stopped" taggedAs UnitTest in new Node:
    val answer: Promise[Unit] = Promise[Unit]()
    val runner = new HistoryPruneRunner(maintenance(), () => Some(answer.future))
    val before = HistoryPruneRunner.running
    runner.start()
    HistoryPruneRunner.running shouldBe before + 1
    eventually(appState.getHistoryPruneCursor() shouldBe Some(BigInt(1)))
    runner.stop()
    eventually(HistoryPruneRunner.running shouldBe before)
    answer.success(()) // an answer that comes after the stop starts nothing
    bodiesBelow shouldBe 7
    appState.getHistoryPruneCursor() shouldBe Some(BigInt(1))

  it should "end, deleting nothing, when the cutoff is not the chain's" taggedAs UnitTest in new Node:
    appState.recordHistoryCutoff(HistoryCutoff(8, blocks(9).hash)).commit() // another block's hash at height 8
    val before = HistoryPruneRunner.running
    val runner = new HistoryPruneRunner(maintenance(), () => None)
    runner.start()
    eventually(HistoryPruneRunner.running shouldBe before)
    bodiesBelow shouldBe 7
    appState.getHistoryPruneCursor() shouldBe None
    appState.getHistoryCompactionPending() shouldBe None

  behavior of "the work that is owed"

  it should "be none with history.chain = none and no window: nothing is started" taggedAs UnitTest in new Node:
    val fresh: HistoryExpiryNode = new HistoryExpiryNode("sepolia") {}
    fresh.seed(5)
    HistoryPruneRunner.owed(fresh.appState) shouldBe false

  it should "be owed for a prune not done, a compaction pending, a window or a tail" taggedAs UnitTest in new Node:
    HistoryPruneRunner.owed(appState) shouldBe true // a cutoff recorded, nothing pruned
    val done: HistoryExpiryNode = new HistoryExpiryNode("sepolia") {}
    done.seed(5)
    done.appState.putHistoryEarliest(BigInt(3), done.genesis.hash.value).commit()
    done.appState.recordHistoryCutoff(HistoryCutoff(3, done.genesis.hash.value)).commit()
    HistoryPruneRunner.owed(done.appState) shouldBe false // pruned to the cutoff already
    done.appState.putHistoryCompactionPending(CompactionSlice.First).commit()
    HistoryPruneRunner.owed(done.appState) shouldBe true
    done.appState.removeHistoryCompactionPending().commit()
    done.appState.setTxIndexWindow(100)
    HistoryPruneRunner.owed(done.appState) shouldBe true
    done.appState.setTxIndexWindow(0)
    done.appState.putHistoryTxIndexTail(2).commit()
    HistoryPruneRunner.owed(done.appState) shouldBe true
