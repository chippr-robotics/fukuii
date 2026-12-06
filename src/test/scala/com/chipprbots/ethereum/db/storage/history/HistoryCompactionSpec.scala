package com.chipprbots.ethereum.db.storage.history

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.EphemOnLayout
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.history.HistoryMaintenance.Next
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 T333 (C9 d5 (d)): the compaction a prune owes. 256 slices per namespace over `b`, `r` and `l`, one at a
  * time, with the configured pause between them; the slice reached is in `history.compaction.pending`; a kill after the
  * end write and before or during the compaction resumes at the next start from the recorded slice; the marker is
  * cleared after the last slice and is never set without a prune. Driven through [[HistoryMaintenance.runOnce]], which
  * says what the runner waits for and does no waiting, so the test reads the pauses and sleeps for none.
  */
class HistoryCompactionSpec extends AnyFlatSpec with Matchers:

  private val Pause = 7.seconds
  private val Settings = HistorySettings(BigInt(0), Pause)
  private val Small = HistoryPruner.Limits(maxBlocks = 4, maxVisited = 8)

  private class Node(layout: Boolean) extends HistoryExpiryNode("sepolia", layout):
    val blocks: Vector[SeededBlock] = seed(12)
    val recording = new RecordingDataSource

    def maintenance(kill: HistoryKillPoints = HistoryKillPoints.None): HistoryMaintenance =
      new HistoryMaintenance(
        new HistoryPruner(stores, lock, Small, kill),
        new HistoryCompaction(appState, recording, kill),
        new TxIndexWindow(stores, () => appState.txIndexWindow, lock),
        appState,
        Settings,
        HistoryMaintenance.Pace(batchPause = 1.milli, poll = 99.seconds)
      )

    /** Runs the maintenance as the runner does (the acknowledgement at once), until it waits `poll`: nothing is due. */
    def drive(m: HistoryMaintenance): Seq[Next] =
      val seen = Vector.newBuilder[Next]
      var next = m.runOnce()
      seen += next
      BoundedLoop.whileDo(next != Next.After(99.seconds)) {
        if next == Next.AwaitAcknowledgement then m.acknowledged()
        next = m.runOnce()
        seen += next
      }
      seen.result()

    def slices: Seq[(Int, Int)] =
      recording.compactions.toSeq.map { case (ns, from, _) =>
        HistoryCompaction.Namespaces.indexWhere(_.toSeq == ns) -> (from.head & 0xff)
      }

  for pathLive <- EphemOnLayout.Both do
    val tag = EphemOnLayout.name(pathLive)
    behavior of "the compaction a prune owes"

    it should s"run 256 slices over b, r and l in order, one at a time, with the configured pause $tag" taggedAs UnitTest in new Node(
      pathLive
    ):
      cutoffAt(blocks(6), BigInt(6) + HistoryPruner.ImmutabilityThreshold)
      val seen: Seq[Next] = drive(maintenance())
      slices shouldBe (for ns <- 0 until 3; s <- 0 until 256 yield ns -> s)
      HistoryCompaction.Namespaces.map(_.toSeq) shouldBe Seq(
        Namespaces.BodyNamespace.toSeq,
        Namespaces.ReceiptsNamespace.toSeq,
        Namespaces.TransactionMappingNamespace.toSeq
      )
      // each slice is followed by the compaction pause, and nothing else is paused that long
      seen.count(_ == Next.After(Pause)) shouldBe 768
      // a slice's keys: [slice, slice + 1), and for the last byte up to a key longer than a hash
      (0 until 3).foreach { ns =>
        (0 until 256).foreach { slice =>
          val (_, from, to) = recording.compactions(ns * 256 + slice)
          withClue(s"namespace $ns, slice $slice: ") {
            from shouldBe Seq(slice.toByte)
            if slice < 255 then to shouldBe Seq((slice + 1).toByte)
            else to shouldBe Seq.fill(HistoryCompaction.KeyBound)(0xff.toByte)
          }
        }
      }
      // the marker is cleared after the last slice
      appState.getHistoryCompactionPending() shouldBe None

    it should s"record the slice it has reached, and clear the marker only after the last $tag" taggedAs UnitTest in new Node(
      pathLive
    ):
      cutoffAt(blocks(6), BigInt(6) + HistoryPruner.ImmutabilityThreshold)
      val m: HistoryMaintenance = maintenance()
      // the prune first: the intent sets the marker at the first slice
      var next: Next = m.runOnce()
      next shouldBe Next.AwaitAcknowledgement
      appState.getHistoryCompactionPending() shouldBe Some(CompactionSlice.First)
      m.acknowledged()
      BoundedLoop.whileDo(appState.getHistoryPruneCursor().isDefined)(m.runOnce())
      // no slice yet: compaction waits for the prune's end write
      recording.compactions shouldBe empty
      appState.getHistoryCompactionPending() shouldBe Some(CompactionSlice.First)
      next = m.runOnce()
      next shouldBe Next.After(Pause)
      appState.getHistoryCompactionPending() shouldBe Some(CompactionSlice(0, 1)) // slice 0 done, 1 is next
      (1 until 256).foreach(_ => m.runOnce())
      appState.getHistoryCompactionPending() shouldBe Some(CompactionSlice(1, 0))
      (256 until 767).foreach(_ => m.runOnce())
      appState.getHistoryCompactionPending() shouldBe Some(CompactionSlice(2, 255)) // the last slice is pending
      m.runOnce() shouldBe Next.After(Pause)
      appState.getHistoryCompactionPending() shouldBe None

    it should s"not compact while the prune is waiting for the head, and keep the marker $tag" taggedAs UnitTest in new Node(
      pathLive
    ):
      cutoffAt(blocks(6), BigInt(3)) // the head is far too near: nothing may be deleted
      val seen: Seq[Next] = drive(maintenance())
      recording.compactions shouldBe empty
      appState.getHistoryPruneCursor() shouldBe Some(BigInt(1))
      appState.getHistoryCompactionPending() shouldBe Some(CompactionSlice.First)
      seen.last shouldBe Next.After(99.seconds)

    it should s"never set the marker without a prune: none, and a cutoff already pruned to $tag" taggedAs UnitTest in new Node(
      pathLive
    ):
      // none: no cutoff, no work
      drive(maintenance()).last shouldBe Next.After(99.seconds)
      appState.getHistoryCompactionPending() shouldBe None
      appState.getHistoryPruneCursor() shouldBe None
      recording.compactions shouldBe empty
      // pruned to the cutoff already: the intent is not written again, so no marker is
      cutoffAt(blocks(6), BigInt(6) + HistoryPruner.ImmutabilityThreshold)
      drive(maintenance())
      appState.getHistoryCompactionPending() shouldBe None
      recording.compactions.clear()
      drive(maintenance())
      appState.getHistoryCompactionPending() shouldBe None
      recording.compactions shouldBe empty

    it should s"change no row: compaction rewrites files, not data $tag" taggedAs UnitTest in new Node(pathLive):
      cutoffAt(blocks(6), BigInt(6) + HistoryPruner.ImmutabilityThreshold)
      val m: HistoryMaintenance = maintenance()
      BoundedLoop.whileDo(
        appState.getHistoryCompactionPending().isEmpty || appState.getHistoryPruneCursor().isDefined
      ) {
        m.runOnce() match
          case Next.AwaitAcknowledgement => m.acknowledged()
          case _                         => ()
      }
      val pruned: Map[(Seq[Byte], Seq[Byte]), Seq[Byte]] =
        rows(Namespaces.BodyNamespace, Namespaces.ReceiptsNamespace, Namespaces.TransactionMappingNamespace)
      BoundedLoop.whileDo(appState.getHistoryCompactionPending().isDefined)(m.runOnce())
      sameRows(
        pruned,
        rows(Namespaces.BodyNamespace, Namespaces.ReceiptsNamespace, Namespaces.TransactionMappingNamespace)
      )

    behavior of s"a kill around the compaction $tag"

    it should "resume at the next start from the recorded slice, after the end write and before any slice" taggedAs UnitTest in new Node(
      pathLive
    ):
      cutoffAt(blocks(6), BigInt(6) + HistoryPruner.ImmutabilityThreshold)
      val killAtEnd: HistoryKillPoints = new HistoryKillPoints:
        def at(p: HistoryKillPoints.Point): Unit =
          if p == HistoryKillPoints.Point.AfterEndWrite then throw new RuntimeException("killed")
      an[RuntimeException] should be thrownBy drive(maintenance(killAtEnd))
      appState.getHistoryPruneCursor() shouldBe None
      appState.getHistoryCompactionPending() shouldBe Some(CompactionSlice.First)
      recording.compactions shouldBe empty
      // the next start: no prune is owed, the compaction runs from slice 0
      drive(maintenance())
      slices shouldBe (for ns <- 0 until 3; s <- 0 until 256 yield ns -> s)
      appState.getHistoryCompactionPending() shouldBe None

    it should "resume at the next start from the slice a kill left pending, compacting it again, during the compaction" taggedAs UnitTest in new Node(
      pathLive
    ):
      cutoffAt(blocks(6), BigInt(6) + HistoryPruner.ImmutabilityThreshold)
      // killed after the 300th slice is compacted and before its marker advances
      val killDuring: HistoryKillPoints = new HistoryKillPoints:
        var compacted = 0
        def at(p: HistoryKillPoints.Point): Unit =
          if p == HistoryKillPoints.Point.AfterSlice then
            compacted += 1
            if compacted == 300 then throw new RuntimeException("killed")
      an[RuntimeException] should be thrownBy drive(maintenance(killDuring))
      slices.size shouldBe 300
      appState.getHistoryCompactionPending() shouldBe Some(CompactionSlice(1, 43)) // slice 299 (1:43) is pending
      recording.compactions.clear()
      drive(maintenance())
      // idempotent: the slice that was compacted is compacted again, and the rest follow, to the last
      slices.head shouldBe (1 -> 43)
      slices.size shouldBe 768 - 299
      slices.last shouldBe (2 -> 255)
      appState.getHistoryCompactionPending() shouldBe None
