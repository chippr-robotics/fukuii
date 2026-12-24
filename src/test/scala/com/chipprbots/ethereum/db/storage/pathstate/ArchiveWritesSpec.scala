package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import scala.util.Random

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.StateLayoutGuard
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 data-model 15.3 to 15.8 (B-1149): what an archive writes of its history, on every route a block takes to
  * the disk and back, held to a full copy of the state after each block.
  */
class ArchiveWritesSpec extends AnyFlatSpec with Matchers with ArchiveChains:

  import PathStateStorage.*
  import PathStateTestKit.*

  private val many = (1 to 40).map(i => i -> (i + 7))

  /** Blocks that replace storage tries in every way: destroyed; destroyed and made again as it was, in one block and in
    * a later one; written before it is destroyed; made again and destroyed again.
    */
  private val replacing: Seq[(String, Seq[Seq[Tx]])] = Seq(
    "destroyed" -> Seq(Seq(delete(bob)), Seq(account(dave, 8, 8))),
    "made again as it was, in the same block" -> Seq(
      Seq(delete(bob), slots(bob, manySlots*), account(dave, 9, 9)),
      Seq(slots(bob, 1 -> 1))
    ),
    "made again as it was, in the same block, and nothing else changed" -> Seq(
      Seq(delete(bob), slots(bob, manySlots*)),
      Seq(slots(bob, 1 -> 1))
    ),
    "made again as it was, in a later block" -> Seq(
      Seq(delete(bob)),
      Seq(account(dave, 1, 2)),
      Seq(slots(bob, manySlots*)),
      Seq(slots(bob, 3 -> 0))
    ),
    "made again otherwise" -> Seq(
      Seq(delete(bob), slots(bob, many*)),
      Seq(delete(bob)),
      Seq(slots(bob, manySlots.take(9)*))
    ),
    "written before it is destroyed" -> Seq(
      Seq(slots(bob, 1 -> 77, 2 -> 0, 900 -> 9), delete(bob)),
      Seq(account(dave, 5, 5))
    ),
    "written, destroyed, made again and written" -> Seq(
      Seq(slots(bob, 1 -> 77, 900 -> 9), delete(bob), slots(bob, many*), slots(bob, 1 -> 0, 2 -> 0, 5 -> 5)),
      Seq(slots(bob, manySlots*))
    ),
    "destroyed twice in one block" -> Seq(
      Seq(delete(bob), slots(bob, many*), delete(bob), slots(bob, 1 -> 1)),
      Seq(delete(bob), slots(carol, 1 -> 1))
    )
  )

  /** Each made `as` a route takes blocks to the disk. */
  private def layeredThenMoved(net: Net, blocks: Seq[Seq[Tx]]): BlockRef =
    val tip = blocks.foldLeft(net.anchor)((parent, txs) => net.layer(parent, txs*))
    net.move(tip) shouldBe a[MoveOutcome.Moved]
    tip

  "A storage trie that is replaced" should "keep its rows, and be read as it was at every height, before and after a reversal" taggedAs
    (UnitTest, ConsensusTest) in {
      for
        (what, blocks) <- replacing
        inPlace <- Seq(true, false)
      do
        withClue(s"$what, ${if inPlace then "in place" else "by layers"}: ") {
          val net = new Net()
          val before = net.held
          if inPlace then blocks.foreach(txs => net.commit(txs*)) else layeredThenMoved(net, blocks)
          val tip = net.anchor
          net.isTheStraightChains()
          net.servesEveryState()
          val after = net.held
          net.move(net.first) shouldBe a[MoveOutcome.Moved]
          net.held shouldBe before
          net.move(tip) shouldBe a[MoveOutcome.Moved]
          net.held shouldBe after
        }
    }

  it should "keep each row it had where the block leaves no new one, also one the block wrote before" taggedAs (
    UnitTest,
    ConsensusTest
  ) in Seq(true, false).foreach { inPlace =>
    val net = new Net()
    val before = net.held
    val block = Seq(slots(bob, 1 -> 77, 2 -> 0, 900 -> 9), delete(bob))
    if inPlace then net.commit(block*) else layeredThenMoved(net, Seq(block))
    net.held.u shouldBe before.u
    net.held.z shouldBe empty
  }

  it should "leave a complete record, above the bound at which `basic` leaves none" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val net = new Net(archive.copy(maxEntriesPerOwnerDelete = 1))
    val before = net.held
    val block = net.commit(delete(bob), delete(alice))
    new ChangesetStorage(net.source).undoOf(block.hash).flatMap(_.toOption).get.incomplete shouldBe false
    net.move(net.first) shouldBe a[MoveOutcome.Moved]
    net.held shouldBe before
  }

  "A record too large to write" should "take no history row with it" taggedAs (UnitTest, ConsensusTest) in {
    val net = new Net(archive.copy(maxRecordBytes = 1L))
    replacing.foreach((_, blocks) => blocks.foreach(txs => net.commit(txs*)))
    layeredThenMoved(net, replacing.head._2)
    net.isTheStraightChains()
    net.servesEveryState()
  }

  "A chain" should "leave the same bytes in place, by layers and by its records" taggedAs (UnitTest, ConsensusTest) in {
    val blocks = replacing.flatMap(_._2)
    val inPlace = new Net()
    blocks.foreach(txs => inPlace.commit(txs*))
    for perBatch <- Seq(1, 3, 256) do
      withClue(s"$perBatch blocks to a batch: ") {
        val byLayers = new Net(archive.copy(maxBlocksPerMove = perBatch))
        val tip = layeredThenMoved(byLayers, blocks)
        byLayers.held shouldBe inPlace.held
        byLayers.records shouldBe inPlace.records
        byLayers.move(byLayers.first) shouldBe a[MoveOutcome.Moved]
        byLayers.held.y shouldBe empty
        byLayers.held.z shouldBe empty
        byLayers.move(tip) shouldBe a[MoveOutcome.Moved]
        byLayers.held shouldBe inPlace.held
        undoRecords(byLayers.source) shouldBe inPlace.records
      }
  }

  it should "leave the same bytes when each block's layer is promoted, as a consensus client's head advances" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    // an account made and destroyed in one transaction, over the dead rows of a trie destroyed before
    val fleeting: Tx = world => delete(bob)(slots(bob, many*)(world))
    val blocks = replacing.flatMap(_._2) ++ Seq(
      Seq(slots(bob, manySlots*)),
      Seq(delete(bob)),
      Seq(fleeting),
      Seq(fleeting, slots(bob, manySlots*), account(dave, 4, 4)),
      Seq(fleeting, slots(carol, 7 -> 7)),
      Seq(slots(bob, 1 -> 1))
    )
    val inPlace = new Net()
    blocks.foreach(txs => inPlace.commit(txs*))
    // executed as it comes, one block ahead of the disk; and three blocks ahead
    for ahead <- Seq(1, 3) do
      withClue(s"$ahead blocks ahead: ") {
        val net = new Net()
        blocks.grouped(ahead).foreach { some =>
          val layers = some.scanLeft(net.anchor)((parent, txs) => net.layer(parent, txs*)).drop(1)
          layers.foreach(net.promote)
        }
        net.held shouldBe inPlace.held
        net.records shouldBe inPlace.records
        net.isTheStraightChains()
        net.servesEveryState()
        val (tip, after) = (net.anchor, net.held)
        net.move(net.first) shouldBe a[MoveOutcome.Moved]
        net.held.y shouldBe empty
        net.held.z shouldBe empty
        net.move(tip) shouldBe a[MoveOutcome.Moved]
        net.held shouldBe after
      }
  }

  /** Random blocks, some of them on forks, and moves of the head up, back and across. */
  private def wander(net: Net, seed: Int, steps: Int): Unit =
    val random = new Random(seed)
    def tx(): Tx =
      val who = Seq(alice, bob, carol, dave, crowd(random.nextInt(crowd.size)))(random.nextInt(5))
      random.nextInt(6) match
        case 0 => delete(who)
        case 1 => account(who, random.nextInt(4), random.nextInt(4))
        case 2 => slots(who, manySlots.take(1 + random.nextInt(40))*)
        case _ => slots(who, Seq.fill(1 + random.nextInt(6))((1 + random.nextInt(45)) -> random.nextInt(3) * 5)*)
    def block(): Seq[Tx] = Seq.fill(1 + random.nextInt(3))(tx())
    def moves(target: BlockRef): Unit =
      val there = net.anchor == target
      val outcome = net.move(target)
      if there then outcome shouldBe MoveOutcome.AlreadyThere else outcome shouldBe a[MoveOutcome.Moved]
      net.anchor shouldBe target
    for step <- 1 to steps do
      withClue(s"seed $seed, step $step: ") {
        random.nextInt(5) match
          case 0 | 1 => net.commit(block()*)
          case 2 =>
            val tip = Seq.fill(1 + random.nextInt(3))(block()).foldLeft(net.anchor)((on, txs) => net.layer(on, txs*))
            moves(tip)
          case 3 =>
            val behind = net.first +: net.pathTo(net.anchor).map(_.ref)
            val fork = behind(behind.size - 1 - random.nextInt(behind.size.min(5)))
            val tip = Seq.fill(1 + random.nextInt(4))(block()).foldLeft(fork)((on, txs) => net.layer(on, txs*))
            moves(tip)
          case _ =>
            val behind = net.first +: net.pathTo(net.anchor).map(_.ref)
            val tip = net.anchor
            moves(behind(behind.size - 1 - random.nextInt(behind.size.min(6))))
            if random.nextBoolean() then moves(tip)
        if step % 4 == 0 then net.isTheStraightChains()
      }
    net.isTheStraightChains()
    net.servesEveryState()

  "Any chain" should "hold at every height what a full copy of that height holds, whatever way the head went" taggedAs
    (UnitTest, ConsensusTest) in {
      for
        seed <- 1 to 3
        perBatch = Seq(1, 2, 256)(seed % 3)
      do wander(new Net(archive.copy(maxBlocksPerMove = perBatch)), seed, steps = 16)
    }

  it should "do so on RocksDB, and behind a buffer that holds the removals a read has to pass" taggedAs (
    UnitTest,
    ConsensusTest,
    DatabaseTest
  ) in dataSources.tail.zipWithIndex.foreach { case ((named, on), n) =>
    withClue(s"$named: ")(
      on(source => wander(new Net(archive.copy(maxBlocksPerMove = 2), source), 100 + n, steps = 16))
    )
  }

  "A move across blocks of one height" should "settle the rows of that height in one batch" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val net = new Net()
    val fork = net.commit(slots(alice, 1 -> 2))
    net.commit(slots(bob, 1 -> 9, 2 -> 9), delete(carol))
    val other = net.layer(fork, slots(bob, 1 -> 9, 3 -> 3), account(dave, 6, 6))
    net.move(other) match
      case moved: MoveOutcome.Moved => (moved.reversed, moved.applied, moved.batches) shouldBe ((1, 1, 1))
      case otherwise                => fail(s"not moved: $otherwise")
    net.isTheStraightChains()
    net.servesEveryState()
  }

  // ---- where the history begins ----

  "A move below the beginning" should "begin the history at the lowest block it reaches, not at the one it ends on" taggedAs
    (UnitTest, ConsensusTest) in {
      for perBatch <- Seq(1, 2, 256) do
        withClue(s"$perBatch blocks to a batch: ") {
          val net = new Net(CommitSettings(maxBlocksPerMove = perBatch))
          net.start shouldBe None
          // with dead rows written over while it was no archive, whose records name no prior there
          val basic = Seq(
            Seq(slots(alice, 1 -> 2)),
            Seq(delete(bob)),
            Seq(slots(bob, manySlots*)),
            Seq(slots(carol, 1 -> 1), account(dave, 2, 2))
          ).map(txs => net.commit(txs*))
          net.reopen(archive.copy(maxBlocksPerMove = perBatch))
          net.start shouldBe Some(ArchiveStart.at(basic.last))
          net.held.y shouldBe empty
          val tip = net.commit(slots(alice, 3 -> 0), delete(carol))
          net.servesEveryState()
          val side =
            Seq(Seq(slots(bob, 2 -> 5)), Seq(delete(alice)), Seq(slots(alice, 1 -> 1)), Seq(account(dave, 3, 3)))
              .foldLeft(basic.head)((on, txs) => net.layer(on, txs*))
          net.move(side) shouldBe a[MoveOutcome.Moved]
          net.start shouldBe Some(ArchiveStart.at(basic.head))
          net.servesEveryState()
          // and back over the blocks from before, by their records or, where one does not hold, up to there
          net.move(basic.head) shouldBe a[MoveOutcome.Moved]
          net.move(tip) shouldBe a[MoveOutcome.Moved]
          net.start shouldBe Some(ArchiveStart.at(basic.head))
          net.servesEveryState()
        }
    }

  "A record from before the archive that knows of no row where there is one" should "not be applied" taggedAs (
    UnitTest,
    ConsensusTest
  ) in {
    val position = PositionKey(Some(owner(bob)), ByteString(0x11.toByte))
    val dead = ByteString(Array.fill[Byte](40)(0xe8.toByte))
    val node = ByteString(Array.fill[Byte](40)(0xe7.toByte))
    val parent = block(1, EmptyRoot)
    val applied = block(2, EmptyRoot)
    val diff = BlockDiff(applied.hash, 2, parent.hash, EmptyRoot, EmptyRoot, Map(position -> Change(None, Some(node))))
    def batch(keepsHistory: Boolean) =
      new MoveBatch(
        at => Option.when(at == position)(dead),
        (_, _, _) => None,
        _ => Some(Right(UndoRecord.of(diff))),
        _ => Some(Right(RedoRecord(applied.hash, 2, parent.hash, EmptyRoot, EmptyRoot, Map(position -> Some(node))))),
        (_, _, _) => fail("no layer is applied"),
        10,
        1000L,
        1000000L,
        keepsHistory
      )
    val step = HeadMovePlan.Forwarded(applied, parent, HeadMovePlan.Source.Record)
    noException should be thrownBy batch(keepsHistory = false).forward(step)
    a[MoveBatch.RedoRefused] should be thrownBy batch(keepsHistory = true).forward(step)
  }

  // ---- kills ----

  /** An in-memory source that keeps what it held after each write, and whose range deletes fail when told to. */
  final private class Recording extends EphemDataSource(Map.empty):
    var after: Vector[Map[java.nio.ByteBuffer, Array[Byte]]] = Vector.empty
    var deletesFail = false
    override def update(updates: Seq[DataUpdate]): Unit =
      super.update(updates)
      after :+= storage
    override def deleteRange(namespace: IndexedSeq[Byte], from: Array[Byte], until: Array[Byte]): Unit =
      if deletesFail then throw new java.io.IOException("killed")
      super.deleteRange(namespace, from, until)

  "A kill after any batch of a move" should "leave the history of the block the disk is at, from where the move goes on" taggedAs
    (UnitTest, ConsensusTest) in {
      val source = new Recording
      val settings = archive.copy(maxBlocksPerMove = 2)
      val net = new Net(settings, source)
      val fork = net.commit(slots(alice, 1 -> 2))
      replacing.take(4).flatMap(_._2).foreach(txs => net.commit(txs*))
      val side = replacing.drop(4).flatMap(_._2).foldLeft(fork)((on, txs) => net.layer(on, txs*))
      source.after = Vector.empty
      net.move(side) shouldBe a[MoveOutcome.Moved]
      source.after.size should be > 5
      source.after.foreach { storage =>
        val again = new Net(settings, new EphemDataSource(storage))
        // the chain's blocks, which a node has the headers of; the layers are gone with the process
        again.remember(net.made.values)
        again.isTheStraightChains()
        again.servesEveryState()
        again.move(fork) match
          case _: MoveOutcome.Moved | MoveOutcome.AlreadyThere => ()
          case other                                           => fail(s"not moved: $other")
        again.isTheStraightChains()
      }
    }

  // ---- the start ----

  "A start" should "begin a history, refuse to stop one, and give one up only when told to, also over a kill" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val source = new Recording
    val net = new Net(source = source)
    net.start shouldBe Some(ArchiveStart.at(net.first))
    net.commit(slots(alice, 1 -> 2), delete(bob))
    def store(settings: CommitSettings) =
      new PathStateStorage(new PathNodeStorage(source), new AppStateStorage(source), 8, settings)

    val refused = the[StateLayoutGuard.Refused] thrownBy store(CommitSettings()).settleHistory(drop = false)
    refused.why should include("holds the state history from block 1")
    refused.why should include("fukuii.state.archive.drop-history = true")
    // an archive told to drop its history keeps it
    store(archive).settleHistory(drop = true)
    net.start shouldBe Some(ArchiveStart.at(net.first))
    net.held.y should not be empty

    // killed between the key and the rows, and then opened as an archive: the old rows are no part of the new history
    source.deletesFail = true
    a[java.io.IOException] should be thrownBy store(CommitSettings()).settleHistory(drop = true)
    net.start shouldBe None
    net.held.y should not be empty
    a[java.io.IOException] should be thrownBy store(archive).settleHistory(drop = false)
    net.start shouldBe None
    source.deletesFail = false
    net.reopen(archive)
    net.held.y shouldBe empty
    net.held.z shouldBe empty
    net.start shouldBe Some(ArchiveStart.at(net.anchor))
    net.commit(slots(bob, manySlots*))
    net.commit(slots(bob, 1 -> 0))
    net.servesEveryState()

    // and given up whole
    store(CommitSettings()).settleHistory(drop = true)
    net.start shouldBe None
    (net.held.y ++ net.held.z) shouldBe empty
    net.reopen(CommitSettings())
    net.commit(slots(bob, 1 -> 4))
    (net.held.y ++ net.held.z) shouldBe empty
  }

  /** Counts the reads of `state.archive`. */
  final private class MarkerReads extends EphemDataSource(Map.empty):
    var reads = 0
    override def get(namespace: IndexedSeq[Byte], key: IndexedSeq[Byte]): Option[IndexedSeq[Byte]] =
      if new String(key.toArray) == ArchiveStart.Key then reads += 1
      super.get(namespace, key)

  "Where the history begins" should "be read at the start and not for each block, in either mode" taggedAs (
    UnitTest,
    DatabaseTest
  ) in Seq(archive, CommitSettings()).foreach { settings =>
    val source = new MarkerReads
    val net = new Net(settings.copy(maxBlocksPerMove = 1), source)
    // the first block of a datadir that became an archive at this start reads what the start wrote
    net.commit(slots(alice, 1 -> 2))
    source.reads = 0
    (1 to 5).foreach(n => net.commit(slots(alice, 1 -> n), delete(carol)))
    val tip = layeredThenMoved(net, Seq(Seq(slots(bob, 1 -> 9)), Seq(slots(bob, 1 -> 8))))
    net.move(net.first) shouldBe a[MoveOutcome.Moved]
    net.move(tip) shouldBe a[MoveOutcome.Moved]
    source.reads shouldBe 0
  }

  "A clear of an archive under `basic`" should "be refused, with nothing written" taggedAs (UnitTest, DatabaseTest) in {
    val source = new Recording
    val net = new Net(source = source)
    net.commit(slots(alice, 1 -> 2))
    val before = source.storage
    // a tool that opened the datadir and did not settle the history
    val tool = new PathStateStorage(
      new PathNodeStorage(source),
      new AppStateStorage(source),
      8,
      CommitSettings(allowsStateDestruction = true)
    )
    val refused = the[StateLayoutGuard.Refused] thrownBy
      tool.clearForResync(net.first.hash, atMillis = 1L, escalation = None)
    refused.why should include("holds the state history from block 1")
    a[StateLayoutGuard.Refused] should be thrownBy tool.destroyStateForNewGenesis()
    source.storage shouldBe before
    tool.anchor shouldBe Some(net.anchor)
  }

  "A block" should "not be committed where the mode and the datadir do not agree on a history" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val source = EphemDataSource()
    val net = new Net(source = source)
    val before = net.held
    net.state = new PathStateStorage(new PathNodeStorage(source), new AppStateStorage(source))
    an[IllegalStateException] should be thrownBy net.commit(slots(alice, 1 -> 2))
    new AppStateStorage(source).removeArchiveStart().commit()
    net.state = new PathStateStorage(new PathNodeStorage(source), new AppStateStorage(source), 8, archive)
    an[IllegalStateException] should be thrownBy net.commit(slots(alice, 1 -> 2))
    net.held shouldBe before
  }

  "The rows of an archive that holds a state" should "be written by no one but its store" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val hash = owner(alice)
    def writers(rows: PathNodeStorage): Seq[() => Any] =
      val (path, node) = (Array[Byte](1), Array.fill[Byte](40)(0xe7.toByte))
      Seq(
        () => rows.writeAccountNode(path, node),
        () => rows.deleteAccountNode(path),
        () => rows.accountNodeUpsert(path, node),
        () => rows.storageNodeUpsert(hash, path, node),
        () => rows.storageNodeRemoval(hash, path),
        () => rows.writeNodesWithDeletes(Seq((Some(hash), path, node)), Nil),
        () => rows.writeNodesWithDeletes(Nil, Seq((None, path)))
      )
    val net = new Net()
    val before = net.held
    val rows = new PathNodeStorage(net.source)
    writers(rows).foreach(write => an[IllegalStateException] should be thrownBy write())
    net.held shouldBe before
    net.commit(slots(alice, 1 -> 2))
    // once its state is cleared a sync writes them, and so it does on any datadir that is no archive
    net.state.clearForResync(net.first.hash, atMillis = 1L, escalation = None)
    writers(rows).foreach(write => noException should be thrownBy write())
    writers(new PathNodeStorage(new Net(CommitSettings()).source)).foreach(write =>
      noException should be thrownBy write()
    )
  }

  "A genesis" should "begin the history in its own batch, over rows that were left, and a clear end it" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val source = new Recording
    val left = (PositionKey.AccountRoot, BigInt(9)) -> StateHistory.Entry.Held(None)
    source.update(new StateHistory(source).updates(Seq(left)))
    val appState = new AppStateStorage(source)
    val store =
      new PathStateStorage(new PathNodeStorage(source), appState, 8, archive.copy(allowsStateDestruction = true))
    val genesis = block(0, EmptyRoot)
    source.after = Vector.empty
    store.commitGenesis(store.genesisLayer(), genesis, None)
    source.after should have size 1
    appState.getArchiveStart() shouldBe Some(ArchiveStart.at(genesis))
    families(source).y shouldBe empty

    source.update(new StateHistory(source).updates(Seq(left)))
    store.destroyStateForNewGenesis()
    appState.getArchiveStart() shouldBe None
    families(source).y shouldBe empty

    store.commitGenesis(store.genesisLayer(), genesis, None)
    source.update(new StateHistory(source).updates(Seq(left)))
    store.clearForResync(genesis.hash, atMillis = 1L, escalation = None)
    appState.getArchiveStart() shouldBe None
    families(source).y shouldBe empty
  }
