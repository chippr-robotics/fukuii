package com.chipprbots.ethereum.db.storage.pathstate

import scala.collection.mutable

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.testing.Tags.*

/** Which changeset records an archive keeps, and that no state is lost with the ones it does not (T357, B-1149). */
class ArchiveRecordsSpec extends AnyFlatSpec with Matchers with ArchiveChains:

  import PathStateStorage.*
  import PathStateTestKit.*

  /** What each block's batch did. */
  final private class Told extends CommitObserver:
    val commits: mutable.ArrayBuffer[Commit] = mutable.ArrayBuffer.empty
    override def committed(commit: Commit): Unit = commits += commit

  private def keeping(blocks: Int, observer: CommitObserver = CommitObserver.Silent): CommitSettings =
    archive.copy(retention = new RetentionPolicy((_, _) => blocks), observer = observer)

  /** A node's own settings under `pruning.mode = "archive"`. */
  private def asConfigured(overrides: String = ""): CommitSettings =
    CommitSettings
      .of(
        StateConfig(
          ConfigFactory
            .parseString(s"""pruning.mode = "archive"\n$overrides""")
            .withFallback(ConfigFactory.load().getConfig("fukuii"))
        ),
        () => None,
        CommitObserver.Silent
      )
      // the chain here has no best block beside its first state
      .copy(checksBestBlock = false)

  private def one(i: Int): Tx = account(dave, i, i)

  private def heightsWithRecords(net: Net): Set[BigInt] =
    undoRecords(net.source).keySet.map(key => BigInt(1, key.slice(1, 9).toArray))

  "An archive" should "serve every state it held after the records of its blocks have gone" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val net = new Net(keeping(3))
    replacing.flatMap(_._2).foreach(txs => net.commit(txs*))
    heightsWithRecords(net) shouldBe (net.anchor.number - 2 to net.anchor.number).toSet
    net.servesEveryState()
    // and goes back and across as far as they reach, leaving the history of the chain it ends on
    val tip = net.anchor
    val fork = net.refAt(tip.number - 3)
    net.move(fork) shouldBe a[MoveOutcome.Moved]
    net.servesEveryState()
    val side = net.layer(fork, slots(bob, 1 -> 9), account(carol, 7, 7))
    net.move(side) shouldBe a[MoveOutcome.Moved]
    net.servesEveryState()
    net.move(tip) shouldBe a[MoveOutcome.Moved]
    net.servesEveryState()
  }

  it should "go back 7,000 blocks and up again, with no finalized block, by its shipped configuration" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val net = new Net(asConfigured())
    val fork = net.commit(one(1))
    for i <- 2 to 7001 do net.commit(one(i))
    val tip = net.anchor
    net.appState.getChangesetPrunedTo() shouldBe Some(BigInt(2))
    // as an attempt at a branch does it, which has to find the way back up again: 7,000 blocks, where a view reaches 1,024
    net.state.withRecordsHeld(fork, Some(tip)) {
      net.move(fork) match
        case moved: MoveOutcome.Moved => (moved.reversed, moved.applied) shouldBe ((7000, 0))
        case other                    => fail(s"not moved: $other")
      net.anchor shouldBe fork
      net.move(tip) match
        case moved: MoveOutcome.Moved => (moved.reversed, moved.applied) shouldBe ((0, 7000))
        case other                    => fail(s"not moved: $other")
    }
    net.anchor shouldBe tip
  }

  it should "refuse a move beyond the records it was told to keep as too deep, and take the one at the bound" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val net = new Net(asConfigured("state.archive.record-blocks = 512"))
    for i <- 1 to 530 do net.commit(one(i))
    val tip = net.anchor
    heightsWithRecords(net) should have size 512
    val before = net.held
    (the[ReorgTooDeep] thrownBy net.move(net.refAt(tip.number - 513))).reason shouldBe ReorgRefusal.Deep
    net.anchor shouldBe tip
    net.held shouldBe before
    net.state.hasFailedClosed shouldBe false
    net.move(net.refAt(tip.number - 512)) shouldBe a[MoveOutcome.Moved]
  }

  /** An archive that kept every record of a chain longer than a batch may prune. */
  private val Long: Int = 2 * RetentionPolicy.CatchUpHeights + 300
  private def keptAll(source: EphemDataSource): Net =
    val net = new Net(archive, source)
    for i <- 1 to Long do net.commit(one(i))
    heightsWithRecords(net) should have size Long
    net

  "The first pruning of an archive that kept every record" should "go a bounded number of heights to a batch, and lose no state" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val told = new Told
    val net = keptAll(EphemDataSource())
    net.reopen(keeping(100, told))
    for i <- 1 to 4 do net.commit(one(Long + i))
    told.commits.map(_.prunedHeights).toList shouldBe List(1024, 1024, 203, 1)
    heightsWithRecords(net) shouldBe (net.anchor.number - 99 to net.anchor.number).toSet
    net.servesEveryState(step = 101)
  }

  it should "do so before the first block an import writes with no record, and say from the first batch that it is under way" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val told = new Told
    var after: Vector[Map[java.nio.ByteBuffer, Array[Byte]]] = Vector.empty
    var watched = false
    val source = new EphemDataSource(Map.empty):
      override def update(updates: Seq[DataUpdate]): Unit =
        super.update(updates)
        if watched then after :+= storage
    val net = keptAll(source)
    net.reopen(keeping(4, told))
    watched = true
    // an import of 10 blocks, whose last 4 keep their records
    val last = net.anchor.number + 10
    val recordsFrom = net.state.importRecordsFrom(last).get
    recordsFrom shouldBe last - 3
    for i <- 1 to 10 do net.imported(recordsFrom, one(Long + i))
    watched = false
    told.commits.map(_.prunedHeights).toList shouldBe List(1024, 1024, 302) ++ List.fill(7)(0)
    told.commits.map(_.recorded).toList shouldBe List(true, true) ++ List.fill(4)(false) ++ List.fill(4)(true)
    // killed after any of its batches, the datadir says that its head cannot be moved back as far as it should be
    after should have size 10
    after.zipWithIndex.foreach { (storage, i) =>
      val again = new Net(keeping(4), new EphemDataSource(storage))
      withClue(s"after block ${i + 1}: ")(again.appState.getStateImportIncomplete().isDefined shouldBe i < 9)
      again.anchor.number shouldBe last - 9 + i
      again.state.hasFailedClosed shouldBe false
    }
    heightsWithRecords(net) shouldBe (last - 3 to last).toSet
    net.servesEveryState(step = 101)
  }
