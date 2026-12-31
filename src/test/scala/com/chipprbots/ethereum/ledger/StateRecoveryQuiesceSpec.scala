package com.chipprbots.ethereum.ledger

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import org.apache.pekko.util.ByteString

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.consensus.engine.BranchHandOff
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.pathstate.PathStateStorage
import com.chipprbots.ethereum.domain.Block
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockchainReader
import com.chipprbots.ethereum.domain.Receipt
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.FenceSignal

/** The fence's quiesce of the state recovery (spec 023 S5b-3, B-829; `s5b-fence-impact.md`, amended after beacon W1):
  *   - step 3, `refuseNew`: a new request is answered Closed with nothing done; the one under way and those queued go
  *     on;
  *   - step 4b, `drain`: the queued are answered Closed, the one under way is awaited, and one that does not end within
  *     the deadline fails the drain loudly, which a retry awaits again;
  *   - the unfence, `reopen`: requests are taken again.
  *
  * The recovery under way is held where it begins, in its walk's first read of a header, by a latch the test opens: no
  * sleep. The reader answers no header, so each recovery ends at once as a missing header once it is let through.
  */
class StateRecoveryQuiesceSpec extends AnyFlatSpec with Matchers:

  implicit private val runtime: IORuntime = IORuntime.global
  implicit private val blockchainConfig: BlockchainConfig =
    com.chipprbots.ethereum.utils.Config.blockchains.blockchainConfig

  private val held = ByteString(Array.fill(32)(0x11.toByte))
  private def head(n: Int): ByteString = ByteString(Array.fill(32)(n.toByte))

  /** A reader with no store behind it: it answers no header, and holds the walk of `held` until `release` opens. */
  final private class HoldingReader extends BlockchainReader(null, null, null, null, null, null, null):
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    override def getBlockHeaderByHash(hash: BlockHash): Option[BlockHeader] =
      if hash.value == held then
        entered.countDown()
        release.await(30, TimeUnit.SECONDS): Unit
      None

  private val sink: StateRecovery.Sink = new StateRecovery.Sink:
    def executed(
        block: Block,
        receipts: Seq[Receipt],
        accessList: Option[com.chipprbots.ethereum.domain.BlockAccessList]
    ): Unit = ()
    def rejected(block: Block, error: BlockExecutionError, above: List[Block]): Unit = ()

  private class Fixture:
    val reader = new HoldingReader
    private val source = EphemDataSource()
    private val state = new PathStateStorage(new PathNodeStorage(source), new AppStateStorage(source))
    val recovery = new StateRecovery(reader, null, null, state, maxBlocks = 2)

    def ask(h: ByteString): StateRecovery.Ticket =
      recovery.requestFor(h, sink, "test", StateRecovery.Authority.ForkChoice)

    /** A recovery under way, held in its walk. */
    def underWay(): StateRecovery.Ticket =
      val ticket = ask(held)
      reader.entered.await(10, TimeUnit.SECONDS) shouldBe true
      ticket

    def outcome(t: StateRecovery.Ticket): StateRecovery.Outcome = t.outcome.get(10, TimeUnit.SECONDS)

  "StateRecovery.refuseNew" should "answer a new request Closed and leave the one under way and the queued alone" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture
    try
      val running = f.underWay()
      val queued = f.ask(head(2))
      f.recovery.refuseNew()
      f.recovery.isRefusingNew shouldBe true
      f.outcome(f.ask(head(3))) shouldBe StateRecovery.Outcome.Closed
      running.outcome.isDone shouldBe false
      queued.outcome.isDone shouldBe false
      f.recovery.inFlight shouldBe 2
      // left alone, they run to their end
      f.reader.release.countDown()
      f.outcome(running) shouldBe a[StateRecovery.Outcome.MissingHeader]
      f.outcome(queued) shouldBe a[StateRecovery.Outcome.MissingHeader]
    finally
      f.reader.release.countDown()
      f.recovery.close()
  }

  "StateRecovery.drain" should "answer the queued Closed, fail loudly while one is under way, and end once it has" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture
    try
      val running = f.underWay()
      val queued = f.ask(head(2))
      f.recovery.refuseNew()
      val timedOut = f.recovery.drain(200.millis).attempt.unsafeRunSync()
      timedOut.left.toOption.collect { case t: StateRecovery.DrainTimedOut => t.deadline } shouldBe Some(200.millis)
      // the queued one was ended by the drain that timed out, the one under way was not
      f.outcome(queued) shouldBe StateRecovery.Outcome.Closed
      running.outcome.isDone shouldBe false
      f.reader.release.countDown()
      // retried: it awaits the one under way, which ends as closed or as what it found
      f.recovery.drain(10.seconds).unsafeRunSync()
      running.outcome.isDone shouldBe true
      f.recovery.inFlight shouldBe 0
      f.outcome(f.ask(head(4))) shouldBe StateRecovery.Outcome.Closed
    finally
      f.reader.release.countDown()
      f.recovery.close()
  }

  it should "fail, doing nothing, unless new requests are refused first" taggedAs (UnitTest, ConsensusTest) in {
    val f = new Fixture
    try
      val running = f.underWay()
      val queued = f.ask(head(2))
      an[IllegalStateException] should be thrownBy f.recovery.drain(1.second).unsafeRunSync()
      queued.outcome.isDone shouldBe false
      f.reader.release.countDown()
      f.outcome(running) shouldBe a[StateRecovery.Outcome.MissingHeader]
      f.outcome(queued) shouldBe a[StateRecovery.Outcome.MissingHeader]
    finally
      f.reader.release.countDown()
      f.recovery.close()
  }

  it should "end at once with nothing under way" taggedAs (UnitTest, ConsensusTest) in {
    val f = new Fixture
    try
      f.recovery.refuseNew()
      f.recovery.drain(1.second).unsafeRunSync()
      // and again: idempotent
      f.recovery.drain(1.second).unsafeRunSync()
    finally f.recovery.close()
  }

  "StateRecovery.reopen" should "fail, changing nothing, while a recovery the drain did not end is still listed" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture
    try
      val running = f.underWay()
      f.recovery.refuseNew()
      f.recovery.drain(200.millis).attempt.unsafeRunSync().isLeft shouldBe true
      an[IllegalStateException] should be thrownBy f.recovery.reopen()
      // still refusing
      f.recovery.isRefusingNew shouldBe true
      f.outcome(f.ask(head(6))) shouldBe StateRecovery.Outcome.Closed
      f.reader.release.countDown()
      f.recovery.drain(10.seconds).unsafeRunSync()
      running.outcome.isDone shouldBe true
      f.recovery.reopen()
      f.recovery.isRefusingNew shouldBe false
    finally
      f.reader.release.countDown()
      f.recovery.close()
  }

  it should "take requests again after a drain" taggedAs (UnitTest, ConsensusTest) in {
    val f = new Fixture
    try
      f.reader.release.countDown()
      f.recovery.refuseNew()
      f.recovery.drain(1.second).unsafeRunSync()
      f.recovery.reopen()
      f.recovery.isRefusingNew shouldBe false
      f.recovery.isClosed shouldBe false
      f.outcome(f.ask(head(5))) shouldBe a[StateRecovery.Outcome.MissingHeader]
    finally f.recovery.close()
  }

  "BranchHandOff.unlessFenced" should "be unbound in effect, and take nothing, while the node is fenced" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val fence = new FenceSignal
    val taken = new java.util.concurrent.atomic.AtomicInteger(0)
    val late = new BranchHandOff.LateBound
    late.isBound shouldBe false
    late.bind(BranchHandOff.unlessFenced(fence) { (_, _) =>
      taken.incrementAndGet(); true
    })
    late.isBound shouldBe true
    late.handOff(head(1), "test") shouldBe true
    fence.raise()
    late.isBound shouldBe false
    late.handOff(head(1), "test") shouldBe false
    taken.get shouldBe 1
    fence.lower()
    late.isBound shouldBe true
    late.handOff(head(1), "test") shouldBe true
    taken.get shouldBe 2
  }

  "the node's unfence step" should "leave alone a state recovery that never refused, a recovery under way or not (beacon W1)" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val f = new Fixture
    val fence = new FenceSignal
    val steps = new com.chipprbots.ethereum.nodebuilder.NodeFenceSteps(
      fence,
      new com.chipprbots.ethereum.consensus.pow.MiningQuiesce(fence, None, None),
      engineApi = None,
      clearEnginePayloads = () => 0,
      stateRecovery = Some(f.recovery),
      pause = _ => cats.effect.IO.unit,
      resume = _ => cats.effect.IO.unit,
      exclusively = _ => Some(()),
      appState = new com.chipprbots.ethereum.db.storage.AppStateStorage(
        com.chipprbots.ethereum.db.dataSource.EphemDataSource()
      )
    )
    // a fence that failed before its step 3 never refused: the unfence finds a recovery under way, and does not fail
    val ticket = f.underWay()
    f.recovery.isRefusingNew shouldBe false
    steps.reopenRecoveries.unsafeRunSync()
    f.reader.release.countDown()
    f.outcome(ticket)
    // one that refuses is reopened
    f.recovery.refuseNew()
    steps.reopenRecoveries.unsafeRunSync()
    f.recovery.isRefusingNew shouldBe false
  }
