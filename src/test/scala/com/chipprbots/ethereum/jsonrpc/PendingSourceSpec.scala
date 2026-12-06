package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import cats.syntax.parallel.*

import scala.annotation.unused
import scala.concurrent.duration.*

import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Millis
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.testing.Tags.*

/** B-624: the mechanics every pending block source shares ([[HeadBoundPendingSource]]): one block for a head, built
  * once for the callers that ask at once, built again when the head moves or, with a `ttl`, when it is that old, and
  * never another block in its place when there is none. B-652: a source that serves its last block (core-geth's pending
  * snapshot) builds on a head it is told of, keeps the last block while the next is built, and tells of each new one;
  * the work `eth_getWork` is given is never that last block.
  */
class PendingSourceSpec extends AnyFlatSpec with Matchers with Eventually:

  implicit val runtime: IORuntime = IORuntime.global

  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(5, Seconds), interval = Span(25, Millis))

  /** A chain of one block, a clock the test sets, and a source whose builds are counted. `snapshot` makes the source
    * one that serves its last block (B-652); `dropsOnRefusal` one that lets go of it when a build is refused (B-657).
    */
  private class Setup(
      ttl: FiniteDuration = 0.seconds,
      buildTime: FiniteDuration = 0.seconds,
      readerWait: FiniteDuration = 5.seconds,
      snapshot: Boolean = false,
      snapshotWait: FiniteDuration = 5.seconds,
      failureBackoff: FiniteDuration = HeadBoundPendingSource.FailureBackoff,
      dropsOnRefusal: Boolean = false
  ) extends EphemBlockchainTestSetup:
    val weight: ChainWeight = ChainWeight.totalDifficultyOnly(1)
    val head: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    blockchainWriter.save(head, Nil, weight, true)

    @volatile var clock: Long = 0L
    @volatile var buildFails: Boolean = false
    @volatile var notBuilt: Option[String] = None
    @volatile var buildDelay: FiniteDuration = buildTime
    // whether a block built on the head is still the one to serve (what it was built for has not changed: the etherbase)
    @volatile var blockIsCurrent: Boolean = true
    // why no block is to be built now, if there is a reason (the source's refusal)
    @volatile var refuses: Option[String] = None
    val builds = new AtomicInteger(0)
    val rebuilds = new AtomicInteger(0)
    val told = new AtomicInteger(0)

    // a world for each block built, so that a block is told from the others by its world too (B-659)
    def newWorld(): InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      blockchain.getBackingMptStorage(-1),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString.empty,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )

    /** A block on the head now; each build is told from the others by its extra data. */
    class TestSource
        extends HeadBoundPendingSource(
          blockchainReader,
          ttl,
          runtime,
          readerWait,
          () => clock,
          snapshotWait,
          failureBackoff
        ):
      override protected def servesLastSnapshot: Boolean = snapshot
      override protected def isCurrent(@unused built: HeadBoundPendingSource.Built): Boolean = blockIsCurrent
      override protected def onNewTemplate(@unused built: HeadBoundPendingSource.Built): Unit = told.incrementAndGet()
      override protected def refusal: IO[Option[String]] = IO(refuses)
      override protected def refusalDropsLastBlock: Boolean = dropsOnRefusal
      override protected def rebuild: IO[Either[String, HeadBoundPendingSource.Built]] =
        IO(rebuilds.incrementAndGet()) *> build

      /** What the owner of a source does when the chain tells it of a new head. */
      def tellHeadMoved(): Unit = headMoved()

      /** What the owner of a source does to build the block it keeps again (the PoW source's recommit). */
      def tellRebuildKept(): IO[Either[String, PendingBlockAndState]] = rebuildKept()

      /** The block last built, whether or not it is on the head. */
      def lastBuiltBlock: Option[HeadBoundPendingSource.Built] = lastBuilt

      /** The block kept, if it is on the head, and how old it is. */
      def keptNow: Option[(HeadBoundPendingSource.Built, FiniteDuration)] = keptOnTheHead

      protected def build: IO[Either[String, HeadBoundPendingSource.Built]] =
        IO.defer {
          // the head is read before the build is counted: a test that sees the count knows which head it is on
          val parent = blockchainReader.getBestBlockHeader.getOrElse(throw new IllegalStateException("no head"))
          val generation = blockchainReader.headGeneration
          val n = builds.incrementAndGet()
          val pendingHeader =
            parent.copy(number = parent.number + 1, parentHash = parent.hash, extraData = ByteString(s"build $n"))
          val built = HeadBoundPendingSource.Built(
            parent.hash,
            generation,
            PendingBlockAndState(PendingBlock(Block(pendingHeader, BlockBody.empty), Nil), newWorld())
          )
          IO.sleep(buildDelay) *>
            (if buildFails then IO.raiseError(new RuntimeException("the build failed"))
             else IO.pure(notBuilt.toLeft(built)))
        }

    val source: TestSource = new TestSource

    /** The head moves to a block on it. */
    def moveHead(): Unit =
      val current = blockchainReader.getBestBlock.getOrElse(head)
      val next =
        current.copy(header = current.header.copy(number = current.header.number + 1, parentHash = current.header.hash))
      blockchainWriter.save(next, Nil, weight, true)

    /** The extra data of the pending block now, which says which build made it. */
    def peeked: Option[ByteString] = source.peek().map(_.block.header.extraData)

  "A pending source" should "build one block for a head, and give it to every reader" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup:
    // nothing is built until a reader asks, and `peek` never asks
    source.peek() shouldBe None
    builds.get shouldBe 0

    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    source.pending() shouldBe Some(first)
    source.template.unsafeRunSync() shouldBe Right(first)
    source.peek() shouldBe Some(first.pendingBlock)
    builds.get shouldBe 1

  it should "build another block for a head that has moved, and serve none built on the head that was left" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup:
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    moveHead()
    // the block of the head that was left is no pending block: not to a reader that waits, nor to one that does not
    source.peek() shouldBe None
    val second: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    second should not be first
    second.pendingBlock.block.header.number shouldBe first.pendingBlock.block.header.number + 1
    builds.get shouldBe 2

  it should "serve a block for as long as its ttl, build it again after, and let peek ignore its age" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(ttl = 2.seconds):
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    clock += 1.second.toNanos
    source.pending() shouldBe Some(first)
    builds.get shouldBe 1

    clock += 1.second.toNanos
    // old now: the readers that build are given another block, the one that never builds still has the last
    source.peek() shouldBe Some(first.pendingBlock)
    val second: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    second should not be first
    builds.get shouldBe 2
    // and that one is young
    source.pending() shouldBe Some(second)
    builds.get shouldBe 2

  it should "keep a block as long as the head stays, with no ttl" taggedAs (UnitTest, RPCTest) in new Setup:
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    clock += 1.hour.toNanos
    source.pending() shouldBe Some(first)
    builds.get shouldBe 1

  it should "run one build for the callers that ask at once" taggedAs (UnitTest, RPCTest) in new Setup(buildTime =
    300.millis
  ):
    val answers: List[Either[String, PendingBlockAndState]] = List.fill(8)(source.template).parSequence.unsafeRunSync()
    builds.get shouldBe 1
    answers.distinct should have size 1
    answers.head.isRight shouldBe true

  it should "answer none when the head is not settled, and build again when asked again" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup:
    notBuilt = Some("the head is still being moved")
    source.template.unsafeRunSync() shouldBe Left("the head is still being moved")
    source.pending() shouldBe None
    source.peek() shouldBe None
    // the failure is remembered for a moment (B-644): the readers that came meanwhile began no build of their own
    builds.get shouldBe 1

    notBuilt = None
    clock += HeadBoundPendingSource.FailureBackoff.toNanos
    source.pending() should not be None

  it should "answer none to a reader whose build fails, raise it to eth_getWork, and build again when asked again" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup:
    buildFails = true
    source.pending() shouldBe None
    source.peek() shouldBe None
    source.template.attempt.unsafeRunSync().left.map(_.getMessage) shouldBe Left("the build failed")
    builds.get shouldBe 1

    buildFails = false
    clock += HeadBoundPendingSource.FailureBackoff.toNanos
    source.pending() should not be None

  it should "answer none to a reader that waits too long, and let the build go on for the next" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(buildTime = 1500.millis, readerWait = 100.millis):
    source.pending() shouldBe None
    // the build under way is joined, not begun again
    val joined: Either[String, PendingBlockAndState] = source.template.unsafeRunSync()
    joined.isRight shouldBe true
    builds.get shouldBe 1
    source.pending() shouldBe joined.toOption

  it should "tell of a block once, when it is built, and not when it is read (B-638)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup:
    source.pending().isDefined shouldBe true
    told.get shouldBe 1
    source.pending()
    source.peek()
    source.template.unsafeRunSync().isRight shouldBe true
    told.get shouldBe 1

    moveHead()
    source.pending().isDefined shouldBe true
    told.get shouldBe 2
    // a build that makes no block tells of none
    moveHead()
    notBuilt = Some("the head is still being moved")
    source.pending() shouldBe None
    told.get shouldBe 2

  // B-680: on the hash layout the head's generation never moves, so a build that ended on a head left meanwhile is kept
  // by the build as a good one; it is no new template, and is not told of
  it should "not tell of a block whose build ended on a head that was left, and tell of the one built on the head there is (B-680)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(buildTime = 300.millis):
    val read: scala.concurrent.Future[Either[String, PendingBlockAndState]] = source.template.unsafeToFuture()
    // the build has read the head it builds on
    eventually(builds.get shouldBe 1)
    moveHead()
    // the caller that began it is given its block, which is on the head that was left, and no one is told of it
    scala.concurrent.Await.result(read, 5.seconds).isRight shouldBe true
    told.get shouldBe 0

    // the next reader is given the block of the head there is, and that is told of
    source.pending().isDefined shouldBe true
    builds.get shouldBe 2
    told.get shouldBe 1

  // B-652: core-geth's pending snapshot, which `pending()` is none before the first build and is never none after
  "A source that serves its last block" should "answer none before its first block is built, and build it for a reader" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true):
    notBuilt = Some("the node is syncing")
    source.peek() shouldBe None
    source.pending() shouldBe None
    source.template.unsafeRunSync() shouldBe Left("the node is syncing")
    // the second reader was answered as the first was, with no build of its own (B-644)
    builds.get shouldBe 1

    notBuilt = None
    clock += HeadBoundPendingSource.FailureBackoff.toNanos
    source.pending().isDefined shouldBe true
    builds.get shouldBe 2

  it should "keep the block the head has left, and serve it while the next is built" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true, snapshotWait = 100.millis):
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    moveHead()
    buildDelay = 800.millis

    // the head has left it, and no reader is given none: not the one that does not wait, nor the ones that wait for the
    // next block for a while and are given the last one when it does not come
    source.peek() shouldBe Some(first.pendingBlock)
    source.pending() shouldBe Some(first)
    source.template.unsafeRunSync() shouldBe Right(first)
    // the readers joined the one build they began, as they do for a head with no block
    builds.get shouldBe 2

    // and the next block is the one served when it is built
    // the block is published before it is told of (PendingSource.told runs after): wait for both
    eventually {
      peeked shouldBe Some(ByteString("build 2"))
      told.get shouldBe 2
    }
    source.pending().map(_.pendingBlock.block.header.extraData) shouldBe Some(ByteString("build 2"))
    builds.get shouldBe 2

  it should "serve the new block to a reader that comes while it is built, if it is built within the wait" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true, snapshotWait = 5.seconds):
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    moveHead()
    buildDelay = 150.millis
    val second: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    second should not be first
    second.pendingBlock.block.header.extraData shouldBe ByteString("build 2")

  it should "serve the last block, and not none, when the next cannot be built" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(
    snapshot = true
  ):
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    moveHead()

    // the head is not settled, or the node is syncing: the block is not made, and the last one stays
    notBuilt = Some("the node is syncing")
    source.pending() shouldBe Some(first)
    source.template.unsafeRunSync() shouldBe Right(first)
    source.peek() shouldBe Some(first.pendingBlock)

    // the build fails: the same, and the failure is not what a reader is given
    notBuilt = None
    buildFails = true
    clock += HeadBoundPendingSource.FailureBackoff.toNanos
    source.pending() shouldBe Some(first)
    source.template.unsafeRunSync() shouldBe Right(first)

    buildFails = false
    clock += HeadBoundPendingSource.FailureBackoff.toNanos
    source.pending() should not be Some(first)

  it should "build on a head it is told of, with no reader asking, and keep that block" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true):
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    builds.get shouldBe 1

    moveHead()
    source.tellHeadMoved()
    // the block is published before it is told of (PendingSource.told runs after): wait for both
    eventually {
      peeked shouldBe Some(ByteString("build 2"))
      told.get shouldBe 2
    }
    builds.get shouldBe 2
    // the block is on the head now, and a reader is given it with no build
    source.pending().map(_.pendingBlock.block.header.extraData) shouldBe Some(ByteString("build 2"))
    source.pending() should not be Some(first)
    builds.get shouldBe 2

    // told again with the head where it is: nothing is built
    source.tellHeadMoved()
    source.tellHeadMoved()
    source.template.unsafeRunSync().isRight shouldBe true
    builds.get shouldBe 2

  it should "build again when told of a head while it builds on the one before" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(
    snapshot = true
  ):
    buildDelay = 300.millis
    source.tellHeadMoved()
    // the first build has read the head it builds on
    eventually(builds.get shouldBe 1)
    moveHead()
    source.tellHeadMoved()
    source.tellHeadMoved()

    // one more build, on the head the first did not see: the two that were told while it ran are one
    eventually(peeked shouldBe Some(ByteString("build 2")))
    builds.get shouldBe 2
    // and it is the only one told of: the first ended on the head that moved during it (B-680)
    eventually(told.get shouldBe 1)
    source.pending().map(_.pendingBlock.block.header.number) shouldBe
      Some(blockchainReader.getBestBlockHeader.map(_.number + 1).get)

  // forge's review of B-652: `work`, which eth_getWork is given, is the block built on the head now and for what the node
  // mines for now, never the last block a snapshot source keeps for the readers of `pending`
  "The work of a source" should "be the block built on the head, built for a miner that finds none, and the one block for the readers of pending" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup:
    val first: PendingBlockAndState = source.work.unsafeRunSync().toOption.getOrElse(fail("no work"))
    builds.get shouldBe 1
    source.work.unsafeRunSync() shouldBe Right(first)
    source.pending() shouldBe Some(first)
    source.template.unsafeRunSync() shouldBe Right(first)
    builds.get shouldBe 1

    // the head moves: the block of the head that was left is no work
    moveHead()
    val second: PendingBlockAndState = source.work.unsafeRunSync().toOption.getOrElse(fail("no work"))
    second should not be first
    builds.get shouldBe 2

  it should "never be the last block of a source that serves its last block, while the next is built" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true, snapshotWait = 100.millis, readerWait = 400.millis):
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    moveHead()
    buildDelay = 3.seconds

    // the readers of pending wait for the snapshot wait, and are given the last block
    source.pending() shouldBe Some(first)
    source.template.unsafeRunSync() shouldBe Right(first)
    // a miner waits for the reader wait, and is given none: not the block of the head that was left
    source.work.unsafeRunSync().isLeft shouldBe true
    // the readers joined the one build, and so did the miner
    builds.get shouldBe 2
    peeked shouldBe Some(ByteString("build 1"))

    // the build goes on, and the next call of the miner is given its block
    eventually(
      source.work.unsafeRunSync().toOption.map(_.pendingBlock.block.header.extraData) shouldBe Some(
        ByteString("build 2")
      )
    )
    builds.get shouldBe 2
    peeked shouldBe Some(ByteString("build 2"))

  it should "be none where the next block is not made, and the fault of a build, and not the last block" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true):
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    moveHead()

    // the head is not settled, or the node is syncing: the readers of pending are given the last block, a miner none
    notBuilt = Some("the node is syncing")
    source.work.unsafeRunSync() shouldBe Left("the node is syncing")
    source.pending() shouldBe Some(first)

    // the build fails: the fault is raised to the miner, as it is for a source with no last block
    notBuilt = None
    buildFails = true
    clock += HeadBoundPendingSource.FailureBackoff.toNanos
    source.work.attempt.unsafeRunSync().left.map(_.getMessage) shouldBe Left("the build failed")
    source.pending() shouldBe Some(first)

    buildFails = false
    clock += HeadBoundPendingSource.FailureBackoff.toNanos
    source.work.unsafeRunSync().isRight shouldBe true
    source.work.unsafeRunSync().toOption should not be Some(first)

  it should "be none for a block that is no longer the one to serve when its build ends, and be it again once it is" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true):
    // the block is built for what the node mines for no longer: the etherbase was changed while it was built
    blockIsCurrent = false
    source.work.unsafeRunSync().isLeft shouldBe true
    builds.get shouldBe 1
    // the readers of pending have it, and no other block is built for the miner's sake
    peeked shouldBe Some(ByteString("build 1"))

    blockIsCurrent = true
    source.work.unsafeRunSync().toOption.map(_.pendingBlock.block.header.extraData) shouldBe Some(
      ByteString("build 1")
    )
    builds.get shouldBe 1

  it should "be none for a miner that waits too long, and be the block the build went on to make for the next call" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(buildTime = 1000.millis, readerWait = 100.millis):
    source.work.unsafeRunSync().isLeft shouldBe true
    builds.get shouldBe 1
    // the build under way is joined, not begun again
    eventually(source.work.unsafeRunSync().isRight shouldBe true)
    builds.get shouldBe 1

  // B-644: a build that made no block is remembered for a moment, for the head it was made on
  "A build that made no block" should "be answered again as it was to the readers that come within the backoff, and made again after it (B-644)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup:
    notBuilt = Some("the head is still being moved")
    source.pending() shouldBe None
    builds.get shouldBe 1

    source.pending() shouldBe None
    source.template.unsafeRunSync() shouldBe Left("the head is still being moved")
    source.work.unsafeRunSync() shouldBe Left("the head is still being moved")
    builds.get shouldBe 1

    // a moment short of the backoff the answer is the same, and at it a reader begins a build
    clock += (HeadBoundPendingSource.FailureBackoff - 1.millis).toNanos
    notBuilt = None
    source.pending() shouldBe None
    builds.get shouldBe 1
    clock += 2.millis.toNanos
    source.pending() should not be None
    builds.get shouldBe 2

  it should "be raised again as it was to the readers that come within the backoff, when it was a fault (B-644)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup:
    buildFails = true
    source.template.attempt.unsafeRunSync().left.map(_.getMessage) shouldBe Left("the build failed")
    source.template.attempt.unsafeRunSync().left.map(_.getMessage) shouldBe Left("the build failed")
    source.pending() shouldBe None
    builds.get shouldBe 1

  it should "be forgotten when the head has moved, and when the source is told that it has (B-644)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true):
    buildFails = true
    source.pending() shouldBe None
    builds.get shouldBe 1

    // the head the failure was made on is left: a reader builds on the new one with no wait
    buildFails = false
    moveHead()
    source.pending() should not be None
    builds.get shouldBe 2

    // told that the head moved with it where it was: the source builds on it, and the failure is not what stops it
    buildFails = true
    moveHead()
    clock += HeadBoundPendingSource.FailureBackoff.toNanos
    source.pending().map(_.pendingBlock.block.header.extraData) shouldBe Some(ByteString("build 2"))
    builds.get shouldBe 3
    buildFails = false
    source.tellHeadMoved()
    eventually(peeked shouldBe Some(ByteString("build 4")))
    builds.get shouldBe 4

  it should "not be remembered where the backoff is 0 (B-644)" taggedAs (UnitTest, RPCTest) in new Setup(
    failureBackoff = 0.seconds
  ):
    buildFails = true
    source.pending() shouldBe None
    source.pending() shouldBe None
    builds.get shouldBe 2

  // B-640, B-657: a source that refuses to build (the PoW source's: the node is syncing) answers at once and builds
  // nothing, for a head or for a reader, and may let go of the block it kept
  "A source that refuses to build" should "answer the refusal at once to every reader, and begin no build (B-640)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true, buildTime = 3.seconds):
    refuses = Some("the node is syncing")
    val began: Long = System.nanoTime()
    source.pending() shouldBe None
    source.peek() shouldBe None
    source.template.unsafeRunSync() shouldBe Left("the node is syncing")
    source.work.unsafeRunSync() shouldBe Left("the node is syncing")
    // no reader waited for a build: each of them would have for three seconds
    (System.nanoTime() - began) should be < 2.seconds.toNanos
    builds.get shouldBe 0

  it should "keep the last block for the readers where it does not let go of it, and serve it" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true, buildTime = 3.seconds):
    buildDelay = 0.seconds
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    moveHead()
    buildDelay = 3.seconds
    refuses = Some("busy")
    val began: Long = System.nanoTime()
    source.pending() shouldBe Some(first)
    source.template.unsafeRunSync() shouldBe Right(first)
    peeked shouldBe Some(ByteString("build 1"))
    (System.nanoTime() - began) should be < 2.seconds.toNanos
    builds.get shouldBe 1

  it should "let go of the last block when it is refused, where the source says to, and answer none at once (B-657)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true, dropsOnRefusal = true, buildTime = 3.seconds):
    buildDelay = 0.seconds
    source.pending().isDefined shouldBe true
    peeked shouldBe Some(ByteString("build 1"))
    moveHead()
    buildDelay = 3.seconds
    refuses = Some("the node is syncing")

    // the head moved and a reader came: the block the head left is let go, and the reader is answered none
    val began: Long = System.nanoTime()
    source.pending() shouldBe None
    (System.nanoTime() - began) should be < 2.seconds.toNanos
    peeked shouldBe None
    source.template.unsafeRunSync() shouldBe Left("the node is syncing")
    builds.get shouldBe 1

    // not refused any more: a block is built on the head, and it is the one served
    refuses = None
    buildDelay = 0.seconds
    source.pending().map(_.pendingBlock.block.header.extraData) shouldBe Some(ByteString("build 2"))
    peeked shouldBe Some(ByteString("build 2"))

  it should "let go of the last block when told of a head it refuses, with no reader asking (B-657)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true, dropsOnRefusal = true):
    source.pending().isDefined shouldBe true
    moveHead()
    refuses = Some("the node is syncing")
    source.tellHeadMoved()
    eventually(peeked shouldBe None)
    builds.get shouldBe 1

  // B-627: the block kept is built again for the head it stands on, and is served until the new one is made
  "A block kept" should "be built again on its head, served meanwhile, and replaced by the new one (B-627)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true):
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    source.keptNow.map(_._1.block) shouldBe Some(first)
    source.lastBuiltBlock.map(_.block) shouldBe Some(first)
    clock += 5.seconds.toNanos
    source.keptNow.map(_._2) shouldBe Some(5.seconds)

    buildDelay = 500.millis
    val again: scala.concurrent.Future[Either[String, PendingBlockAndState]] =
      source.tellRebuildKept().unsafeToFuture()
    eventually(rebuilds.get shouldBe 1)
    // the build is under way, and the block kept is the one served: a reader builds nothing and waits for nothing
    source.pending() shouldBe Some(first)
    source.work.unsafeRunSync() shouldBe Right(first)
    peeked shouldBe Some(ByteString("build 1"))
    // the one build, begun, is the second
    builds.get shouldBe 2

    val second: PendingBlockAndState = scala.concurrent.Await.result(again, 5.seconds).getOrElse(fail("not rebuilt"))
    second should not be first
    peeked shouldBe Some(ByteString("build 2"))
    source.pending() shouldBe Some(second)
    told.get shouldBe 2
    // the new block is young
    source.keptNow.map(_._2) shouldBe Some(0.seconds)

  it should "be built again once for the callers that ask while a build is under way, and not where the head has moved" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true):
    source.pending().isDefined shouldBe true
    buildDelay = 300.millis
    val calls: List[Either[String, PendingBlockAndState]] =
      List.fill(4)(source.tellRebuildKept()).parSequence.unsafeRunSync()
    calls.forall(_.isRight) shouldBe true
    calls.distinct should have size 1
    builds.get shouldBe 2

    // the head moves: the block kept is not on it, and there is none to build again
    moveHead()
    source.keptNow shouldBe None
    source.lastBuiltBlock.isDefined shouldBe true

  it should "answer a refusal, and a failure it remembers, as a reader is answered, when it is built again (B-627, B-644)" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true, dropsOnRefusal = true):
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    refuses = Some("the node is syncing")
    source.tellRebuildKept().unsafeRunSync() shouldBe Left("the node is syncing")
    // let go, as for a reader
    peeked shouldBe None
    refuses = None

    val second: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    second should not be first
    buildFails = true
    source.tellRebuildKept().attempt.unsafeRunSync().left.map(_.getMessage) shouldBe Left("the build failed")
    // the failure is remembered: a second call is answered with it, and builds nothing
    val buildsSoFar: Int = builds.get
    source.tellRebuildKept().attempt.unsafeRunSync().left.map(_.getMessage) shouldBe Left("the build failed")
    builds.get shouldBe buildsSoFar
    // and the block kept is the one served still
    source.pending() shouldBe Some(second)

  // B-659: a reader that found the state of the pending block stale answered "pending state is not available" and told the
  // source, which lets that block go: the next reader is given another, built on a fresh view, and not the same again
  "A block whose state a reader found stale" should "be let go, and the next reader be given another" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true):
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    peeked shouldBe Some(ByteString("build 1"))

    source.discard(first.worldState)
    peeked shouldBe None
    source.pending().isDefined shouldBe true
    peeked shouldBe Some(ByteString("build 2"))
    source.pending().map(_.worldState) should not be Some(first.worldState)
    builds.get shouldBe 2

  it should "be let go by a source that serves no last block as well" taggedAs (UnitTest, RPCTest) in new Setup:
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    source.discard(first.worldState)
    val second: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    second should not be first
    builds.get shouldBe 2

  it should "leave every other block where it is: a world the source never kept lets go of nothing" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup(snapshot = true):
    val first: PendingBlockAndState = source.pending().getOrElse(fail("no pending block"))
    source.discard(newWorld())
    peeked shouldBe Some(ByteString("build 1"))
    source.pending() shouldBe Some(first)
    builds.get shouldBe 1

    // a snapshot source still keeps the block of a head that was left for its readers, and it goes when named as well
    moveHead()
    source.discard(first.worldState)
    peeked shouldBe None

  "A node with no pending source" should "have no pending block, and no work" taggedAs (UnitTest, RPCTest) in {
    PendingSource.Unavailable.peek() shouldBe None
    PendingSource.Unavailable.pending() shouldBe None
    PendingSource.Unavailable.template.unsafeRunSync().isLeft shouldBe true
    PendingSource.Unavailable.work.unsafeRunSync().isLeft shouldBe true
  }
