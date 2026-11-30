package com.chipprbots.ethereum.db.storage.pathstate

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import scala.collection.mutable

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.DataSource.*
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.testing.Tags.*

/** B-608: a reader that wakes from the batch of a head move is not refused the state of a block the move has passed.
  *
  * A move of the head over executed blocks (a consensus client's fork choice after a run of `newPayload`) writes them
  * in one batch. A reader waits out the batch ([[StateMoveLog.awaitRest]]) and is woken the moment it has settled,
  * while the writer still has to build the window of ancestors and drop the layers of the blocks it passed
  * ([[PathStateStorage.moveHead]], `movedBy`). In that stretch the anchor is the new head, the records lead to every
  * block the move passed, and the layers of those blocks are still kept. Eight traces of the new head's block, each
  * waiting for the batch, were all refused in it ("missing trie node: the state of that block is not held").
  *
  * The stretch is stood in by the data source: the first read the writer makes after the batch has returned is the
  * read-back of what it wrote, which is after the epoch is at rest and before the layers go. One thread of the reader
  * runs there and is waited for: no sleep, and the same interleaving every run.
  */
class HeadMoveReadersSpec extends AnyFlatSpec with Matchers with LayerChains with PlannedMoves:

  import PathStateTestKit.*

  /** A source that lets a test stand on the writer's thread right after a write has returned. */
  final private class Standing extends EphemDataSource(Map.empty):
    private val writer = new AtomicReference[Thread](null)
    @volatile var afterWrite: () => Unit = () => ()
    override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
      super.update(dataSourceUpdates)
      writer.set(Thread.currentThread)
    private def stand(): Unit =
      if writer.get eq Thread.currentThread then
        writer.set(null)
        afterWrite()
    override def get(namespace: Namespace, key: Key): Option[Value] =
      stand()
      super.get(namespace, key)

  final private class Net:
    val source = new Standing
    val chain = new Chain(source = source)
    val links: mutable.Map[ByteString, HeadMovePlan.Link] =
      mutable.Map(chain.first.hash -> HeadMovePlan.Link(chain.first, hashOf("block 0")))

    /** A chain of executed blocks on the anchor, each kept as a layer on the one before. */
    def layered(count: Int): Vector[BlockRef] =
      (1 to count)
        .foldLeft(Vector(chain.first)) { (done, n) =>
          val block = chain.on(done.last)(slots(alice, n -> (n + 1)), account(dave, n, n))
          links(block.ref.hash) = HeadMovePlan.Link(block.ref, block.parent.hash)
          block.layered()
          done :+ block.ref
        }
        .tail

    def move(target: BlockRef): PathStateStorage.MoveOutcome =
      chain.state.moveHead(target, links.get, chunk => chain.pointer(chunk.head))

    /** `read`, on a thread of its own that is waited for; what it threw, or what it returned. */
    def onAnotherThread[A](read: => A): Either[Throwable, A] =
      val outcome = new AtomicReference[Either[Throwable, A]](null)
      val thread = new Thread(() =>
        outcome.set(
          try Right(read)
          catch case e: Throwable => Left(e)
        )
      )
      thread.start()
      thread.join(TimeUnit.SECONDS.toMillis(30))
      thread.isAlive shouldBe false
      outcome.get

  "A reader that wakes from the batch of a head move" should
    "be given the state of a block the move passed, though its layer is not dropped yet (B-608)" taggedAs
    (UnitTest, ConsensusTest) in {
      val net = new Net
      val blocks = net.layered(6)
      val (head, behind) = (blocks.last, blocks.init)
      behind.foreach(block => net.chain.state.holdsLayer(block) shouldBe true)

      var readers = 0
      net.source.afterWrite = () =>
        readers += 1
        // the batch has settled: the anchor, the records and the best block are the new head's...
        net.chain.state.clock.atRest.map(_._2) shouldBe Some(Some(head))
        net.chain.appState.getBestBlockInfo().hash shouldBe head.hash
        // ...and the layers of the blocks the move passed are kept still
        behind.foreach(block => net.chain.state.holdsLayer(block) shouldBe true)
        // every door a reader reads a block behind the head through
        behind.foreach { block =>
          withClue(s"block ${block.show}: ") {
            val read = net.onAnotherThread {
              ReadScope.run(net.chain.readThrough(net.chain.state.readOnlyInScope(block), block))
              ReadScope.run(net.chain.readThrough(net.chain.state.throwawayInScope(block), block))
              net.chain.readThrough(net.chain.state.readOnlyForPeer(block), block)
            }
            read shouldBe Right(())
          }
        }

      net.move(head) shouldBe a[PathStateStorage.MoveOutcome.Moved]
      readers shouldBe 1
      // the layers of the blocks the move passed went with it, as before
      behind.foreach(block => net.chain.state.holdsLayer(block) shouldBe false)
      net.chain.state.anchor shouldBe Some(head)
    }

  it should "still be refused a block that is no block of the chain, which a layer is kept for" taggedAs
    (UnitTest, ConsensusTest) in {
      val net = new Net
      val blocks = net.layered(4)
      val head = blocks.last
      // a block at the height of the first of them, on the anchor, of another branch: kept beside the disk
      val sibling = net.chain.on(net.chain.first)(slots(bob, 1 -> 9))
      sibling.layered()
      net.chain.state.holdsLayer(sibling.ref) shouldBe true

      var checked = false
      net.source.afterWrite = () =>
        checked = true
        val refusal = net.onAnotherThread(ReadScope.run(net.chain.state.readOnlyInScope(sibling.ref)))
        refusal.left.toOption.collect { case unavailable: StateUnavailable => unavailable.askAgain } shouldBe Some(
          false
        )

      net.move(head) shouldBe a[PathStateStorage.MoveOutcome.Moved]
      checked shouldBe true
    }
