package com.chipprbots.ethereum.db.storage.history

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.history.HistoryKillPoints.Point
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 T297 and the exit criterion of Phase 19 (C9 d5, "kill safety, step by step"): a prune killed at every step
  * (after the intent, inside a batch, after a batch, before the end write, after the end write) and started again from
  * what the store holds ends where an uninterrupted run ends: no body, receipt or transaction-index row below the
  * cutoff survives (the genesis body excepted), and no row at or above it was touched. The kill points are injected
  * ([[HistoryKillPoints]]), so the matrix is deterministic and waits for nothing.
  */
class HistoryPrunerKillSpec extends AnyFlatSpec with Matchers:

  private val Small = HistoryPruner.Limits(maxBlocks = 3, maxVisited = 4)
  private val Last = 15
  private val CutoffNumber = 8

  private case object Killed extends RuntimeException("killed", null, false, false)

  /** Throws at the `occurrence`-th time `point` is reached; counts every time each point is reached. */
  final private class Kill(point: Option[HistoryKillPoints.Point], occurrence: Int) extends HistoryKillPoints:
    val seen: scala.collection.mutable.Map[Point, Int] =
      scala.collection.mutable.Map.empty[HistoryKillPoints.Point, Int].withDefaultValue(0)
    def at(p: HistoryKillPoints.Point): Unit =
      seen(p) += 1
      if point.contains(p) && seen(p) == occurrence then throw Killed

  private class Node(chain: String, layout: Boolean) extends HistoryExpiryNode(chain, layout):
    val blocks: Vector[SeededBlock] = seed(Last)
    cutoffAt(blocks(CutoffNumber), BigInt(CutoffNumber) + HistoryPruner.ImmutabilityThreshold)
    def everything: Map[(Seq[Byte], Seq[Byte]), Seq[Byte]] =
      rows(
        Namespaces.BodyNamespace,
        Namespaces.ReceiptsNamespace,
        Namespaces.TransactionMappingNamespace,
        Namespaces.AppStateNamespace,
        Namespaces.HeaderNamespace,
        Namespaces.HeightsNamespace,
        Namespaces.ChainWeightNamespace
      )

    val before: Map[(Seq[Byte], Seq[Byte]), Seq[Byte]] = everything

    private def fail(message: String): Nothing = throw new AssertionError(message)

    def run(kill: HistoryKillPoints): Unit = prune(new HistoryPruner(stores, lock, Small, kill))

    /** What a restart does: a new pruner begins from what the store holds (or finds nothing left), is acknowledged anew
      * and runs to the end.
      */
    def resume(): Unit =
      val p = new HistoryPruner(stores, lock, Small)
      p.begin() match
        case HistoryPruner.Begin.Begun(_, _, _) =>
          p.acknowledged()
          var step = p.step()
          BoundedLoop.whileDo(step.isInstanceOf[HistoryPruner.Step.Pruned]) { step = p.step() }
          step shouldBe HistoryPruner.Step.Reached
          p.finish() shouldBe true
        case HistoryPruner.Begin.Idle(_) => ()
        case other                       => fail(s"the restart did not begin: $other")

  /** The state an uninterrupted prune ends in, and how often each kill point is reached on the way. */
  private def uninterrupted(chain: String, layout: Boolean): (Map[(Seq[Byte], Seq[Byte]), Seq[Byte]], Kill) =
    val node = new Node(chain, layout)
    val counting = new Kill(None, 0)
    node.run(counting)
    (node.everything, counting)

  for
    chain <- Seq("sepolia", "etc")
    pathLive <- EphemOnLayout.Both
  do
    val (baseline, reached) = uninterrupted(chain, pathLive)
    val points = HistoryKillPoints.Point.values.toSeq.filter(reached.seen.contains)

    behavior of s"a prune killed at every step ($chain) ${EphemOnLayout.name(pathLive)}"

    it should "reach every kill point of the prune the matrix covers" taggedAs UnitTest in {
      points.toSet shouldBe Set(
        HistoryKillPoints.Point.AfterIntent,
        HistoryKillPoints.Point.InsideBatch,
        HistoryKillPoints.Point.AfterBatch,
        HistoryKillPoints.Point.BeforeEndWrite,
        HistoryKillPoints.Point.AfterEndWrite
      )
      reached.seen(HistoryKillPoints.Point.InsideBatch) should be > 1
    }

    for
      point <- points
      occurrence <- 1 to reached.seen(point)
    do
      it should s"resume to the end of an uninterrupted run, killed at $point #$occurrence" taggedAs UnitTest in new Node(
        chain,
        pathLive
      ):
        val killed = new Kill(Some(point), occurrence)
        an[Killed.type] should be thrownBy run(killed)
        // at the kill: the cutoff is in force at once; a kill inside a batch or before the end write deleted nothing of
        // that batch, and nothing at or above the cutoff was ever touched
        blocks.drop(CutoffNumber).foreach { b =>
          withClue(s"block ${b.number}: ") {
            hasBody(b) shouldBe true
            hasReceipts(b) shouldBe true
            ownedRows(b) shouldBe 2
          }
        }
        hasBody(blocks.head) shouldBe true
        if point == HistoryKillPoints.Point.AfterIntent then
          sameRows(
            before.filter(_._1._1 != Namespaces.AppStateNamespace.toSeq),
            everything.filter(_._1._1 != Namespaces.AppStateNamespace.toSeq)
          )
        // started again, as a restart does: a new pruner reads the cursor, is acknowledged anew, and ends the work
        resume()
        sameRows(baseline, everything)
        blocks.slice(1, CutoffNumber).foreach { b =>
          hasBody(b) shouldBe false
          hasReceipts(b) shouldBe false
          ownedRows(b) shouldBe 0
        }
        appState.getHistoryPruneCursor() shouldBe None

    it should "end a prune whose end write was made without running the work again" taggedAs UnitTest in new Node(
      chain,
      pathLive
    ):
      run(HistoryKillPoints.None)
      val done = everything
      val again = new HistoryPruner(stores, lock, Small)
      again.begin() shouldBe a[HistoryPruner.Begin.Idle]
      sameRows(done, everything)
