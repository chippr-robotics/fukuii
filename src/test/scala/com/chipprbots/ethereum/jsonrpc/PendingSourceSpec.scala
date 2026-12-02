package com.chipprbots.ethereum.jsonrpc

import java.util.concurrent.atomic.AtomicInteger

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import cats.syntax.parallel.*

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.consensus.blocks.PendingBlock
import com.chipprbots.ethereum.consensus.blocks.PendingBlockAndState
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.ledger.InMemoryWorldStateProxy
import com.chipprbots.ethereum.testing.Tags.*

/** B-624: the mechanics every pending block source shares ([[HeadBoundPendingSource]]): one block for a head, built
  * once for the callers that ask at once, built again when the head moves or, with a `ttl`, when it is that old, and
  * never another block in its place when there is none.
  */
class PendingSourceSpec extends AnyFlatSpec with Matchers:

  implicit val runtime: IORuntime = IORuntime.global

  /** A chain of one block, a clock the test sets, and a source whose builds are counted. */
  private class Setup(
      ttl: FiniteDuration = 0.seconds,
      buildTime: FiniteDuration = 0.seconds,
      readerWait: FiniteDuration = 5.seconds
  ) extends EphemBlockchainTestSetup:
    val weight: ChainWeight = ChainWeight.totalDifficultyOnly(1)
    val head: Block = Block(Fixtures.Blocks.Block3125369.header, Fixtures.Blocks.Block3125369.body)
    blockchainWriter.save(head, Nil, weight, true)

    @volatile var clock: Long = 0L
    @volatile var buildFails: Boolean = false
    @volatile var notBuilt: Option[String] = None
    val builds = new AtomicInteger(0)

    val world: InMemoryWorldStateProxy = InMemoryWorldStateProxy(
      storagesInstance.storages.evmCodeStorage,
      blockchain.getBackingMptStorage(-1),
      (number: BigInt) => blockchainReader.getBlockHeaderByNumber(number).map(_.hash.value),
      UInt256.Zero,
      ByteString.empty,
      noEmptyAccounts = false,
      ethCompatibleStorage = true
    )

    /** A block on the head now; each build is told from the others by its extra data. */
    val source: HeadBoundPendingSource =
      new HeadBoundPendingSource(blockchainReader, ttl, runtime, readerWait, () => clock):
        protected def build: IO[Either[String, HeadBoundPendingSource.Built]] =
          IO.defer {
            val n = builds.incrementAndGet()
            val parent = blockchainReader.getBestBlockHeader.getOrElse(throw new IllegalStateException("no head"))
            val generation = blockchainReader.headGeneration
            val pendingHeader =
              parent.copy(number = parent.number + 1, parentHash = parent.hash, extraData = ByteString(s"build $n"))
            val built = HeadBoundPendingSource.Built(
              parent.hash,
              generation,
              PendingBlockAndState(PendingBlock(Block(pendingHeader, BlockBody.empty), Nil), world)
            )
            IO.sleep(buildTime) *>
              (if buildFails then IO.raiseError(new RuntimeException("the build failed"))
               else IO.pure(notBuilt.toLeft(built)))
          }

    /** The head moves to a block on it. */
    def moveHead(): Unit =
      val next = head.copy(header = head.header.copy(number = head.header.number + 1, parentHash = head.header.hash))
      blockchainWriter.save(next, Nil, weight, true)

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

    notBuilt = None
    source.pending() should not be None

  it should "answer none to a reader whose build fails, raise it to eth_getWork, and build again when asked again" taggedAs (
    UnitTest,
    RPCTest
  ) in new Setup:
    buildFails = true
    source.pending() shouldBe None
    source.peek() shouldBe None
    source.template.attempt.unsafeRunSync().left.map(_.getMessage) shouldBe Left("the build failed")

    buildFails = false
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

  "A node with no pending source" should "have no pending block, and no work" taggedAs (UnitTest, RPCTest) in {
    PendingSource.Unavailable.peek() shouldBe None
    PendingSource.Unavailable.pending() shouldBe None
    PendingSource.Unavailable.template.unsafeRunSync().isLeft shouldBe true
  }
