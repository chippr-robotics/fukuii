package com.chipprbots.ethereum.db.storage.pathstate

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.db.dataSource.DataSourceUpdate
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.BlockBodiesStorage
import com.chipprbots.ethereum.db.storage.BlockHeadersStorage
import com.chipprbots.ethereum.db.storage.BlockNumberMappingStorage
import com.chipprbots.ethereum.db.storage.ChainWeightStorage
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.domain.BlockBody
import com.chipprbots.ethereum.domain.BlockHash
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.domain.BlockNumber
import com.chipprbots.ethereum.domain.ChainWeight
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.domain.appstate.BlockInfo
import com.chipprbots.ethereum.testing.Tags.*

/** What a sync that ends on the unified state layout writes, and in how many writes (spec 018 C5a part 5b): the pivot's
  * header and its place in the index, its weight, the best block, the recoveries' flags and the heal's marker, with the
  * state's anchor, in one synced batch.
  */
class SyncHandoffSpec extends AnyFlatSpec with Matchers:
  import PathStateTestKit.*

  final private class Counting extends EphemDataSource(Map.empty):
    @volatile var plain = 0
    @volatile var synced = 0

    /** The heights each plain write deleted from the index of blocks by number, in the order written. */
    @volatile var indexDeletes: Vector[Seq[BigInt]] = Vector.empty[Seq[BigInt]]
    override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
      plain += 1
      dataSourceUpdates.foreach {
        case DataSourceUpdate(ns, remove, _) if ns == Namespaces.HeightsNamespace && remove.nonEmpty =>
          indexDeletes = indexDeletes :+ remove.map(k => BigInt(k.toArray))
        case _ => ()
      }
      super.update(dataSourceUpdates)
    override def updateSync(dataSourceUpdates: Seq[DataUpdate]): Unit =
      synced += 1
      super.update(dataSourceUpdates)

  /** A datadir of the unified layout at the end of a sync, and the pivot's header over the state the sync wrote. */
  private class Synced:
    val source = new Counting
    val hashed = new HashedState
    val appState = new AppStateStorage(source)
    val headers = new BlockHeadersStorage(source)
    val numbers = new BlockNumberMappingStorage(source)
    val weights = new ChainWeightStorage(source)
    val bodies = new BlockBodiesStorage(source)
    val rows = new PathNodeStorage(source)
    writeState(rows, hashed.positions())
    appState.putStateLayout().and(appState.markDatadirCreated(countsExact = false)).commit()
    val state = new PathStateStorage(rows, appState)
    val handoff =
      new SyncHandoff(state, rows, appState, headers, numbers, weights, bodies, new EvmCodeStorage(source))
    val pivot: BlockHeader =
      Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(5000), stateRoot = TrieRoot(hashed.root))
    val weight: ChainWeight = ChainWeight.totalDifficultyOnly(BigInt(123456789))
    source.plain = 0
    source.synced = 0

    def commit(storage: Boolean = true, code: Boolean = true, clean: Boolean = true): Boolean =
      handoff.commit(pivot, weight, storageRecoveryDone = storage, bytecodeRecoveryDone = code, cleanDecision = clean)

  "The hand-off of a sync" should "write the pivot's block records with the state's anchor, in one synced write" taggedAs UnitTest in {
    val s = new Synced

    s.commit() shouldBe false

    withClue("one write, synced: ")((s.source.synced, s.source.plain) shouldBe (1, 0))
    val hash = s.pivot.hash.value
    s.headers.get(hash) shouldBe Some(s.pivot)
    withClue("the pivot's place in the index of blocks by number moves with the state: ") {
      s.numbers.get(BigInt(5000)) shouldBe Some(hash)
    }
    s.weights.get(hash) shouldBe Some(s.weight)
    s.appState.getBestBlockInfo() shouldBe BlockInfo(hash, 5000)
    s.state.anchor shouldBe Some(BlockRef(hash, 5000, s.hashed.root))
    s.appState.getStateOrigin() shouldBe Some(BlockRef(hash, 5000, s.hashed.root))
    s.appState.isSnapSyncDone() shouldBe true
    s.appState.isStorageRecoveryDone() shouldBe true
    s.appState.isBytecodeRecoveryDone() shouldBe true
  }

  // spec 018 C5a part 10 (forge): an earlier, higher pivot's bootstrap stored its header and its place in the index
  it should "leave no entry of the index by number above the pivot" taggedAs UnitTest in {
    val s = new Synced
    val other = ByteString(Array.fill[Byte](32)(0x42))
    s.numbers
      .put(BigInt(5001), other)
      .and(s.numbers.put(BigInt(5100), other))
      .and(s.numbers.put(BigInt(4999), other))
      .and(s.appState.putSnapSyncBootstrapTarget(5100))
      .commit()
    s.source.plain = 0

    s.commit()

    withClue("deleted before the one synced write, which makes them durable with it: ") {
      (s.source.synced, s.source.plain) shouldBe (1, 1)
    }
    (5001 to 5100).flatMap(n => s.numbers.get(BigInt(n))) shouldBe empty
    withClue("below the pivot the header download's entries stay: ")(s.numbers.get(BigInt(4999)) shouldBe Some(other))
    s.numbers.get(BigInt(5000)) shouldBe Some(s.pivot.hash.value)
  }

  // forge: a pivot lowered after an escalation (B-307, B-310), with the download's target still at the higher one
  it should "take the header download's cursors no higher than the pivot, and keep its target" taggedAs UnitTest in {
    val s = new Synced
    s.appState
      .putBackfillTarget(5300)
      .and(s.appState.putBackfillTargetHash(ByteString(Array.fill[Byte](32)(0x43))))
      .and(s.appState.putBackfillBestHeader(5200))
      .and(s.appState.putBackfillBestBody(5100))
      .and(s.appState.putBackfillBestReceipt(4000))
      .commit()

    s.commit()

    val hash = s.pivot.hash.value
    s.appState.getBackfillTarget() shouldBe BigInt(5000)
    s.appState.getBackfillTargetHash() shouldBe Some(hash)
    (s.appState.getBackfillBestHeader(), s.appState.getBackfillBestHeaderHash()) shouldBe (BigInt(5000), Some(hash))
    s.appState.getBackfillBestBody() shouldBe BigInt(5000)
    withClue("a cursor below the pivot stays: ")(s.appState.getBackfillBestReceipt() shouldBe BigInt(4000))
    (5001 to 5300).flatMap(n => s.numbers.get(BigInt(n))) shouldBe empty

    // a download below the pivot is left as it is
    val below = new Synced
    below.appState.putBackfillTarget(5000).and(below.appState.putBackfillBestHeader(1200)).commit()
    below.commit()
    (below.appState.getBackfillTarget(), below.appState.getBackfillBestHeader()) shouldBe (BigInt(5000), BigInt(1200))
    below.appState.getBackfillTargetHash() shouldBe None
  }

  // B-329 (mutation pass): the range of the trim, to the key
  it should "delete the index from the pivot's next height to the highest, in chunks of IndexTrimChunk, and no more" taggedAs UnitTest in {
    val s = new Synced
    val chunk = PathStateStorage.IndexTrimChunk
    val other = ByteString(Array.fill[Byte](32)(0x42))
    val highest = 5000 + 2 * chunk + 5
    s.numbers
      .put(BigInt(5001), other)
      .and(s.numbers.put(BigInt(5000 + chunk), other))
      .and(s.numbers.put(BigInt(5001 + chunk), other))
      .and(s.numbers.put(BigInt(highest), other))
      // the state does not say there is an entry here: it is not the trim's to delete
      .and(s.numbers.put(BigInt(highest + 1), other))
      .and(s.appState.putSnapSyncBootstrapTarget(highest))
      .commit()
    s.source.indexDeletes = Vector.empty

    s.commit()

    withClue("three chunks, each of the chunk's size but the last, none at the pivot's own height: ") {
      s.source.indexDeletes.map(_.size) shouldBe Vector(chunk, chunk, 5)
      s.source.indexDeletes.map(_.min) shouldBe Vector(BigInt(5001), BigInt(5001 + chunk), BigInt(5001 + 2 * chunk))
      s.source.indexDeletes.map(_.max) shouldBe Vector(BigInt(5000 + chunk), BigInt(5000 + 2 * chunk), BigInt(highest))
    }
    (s.numbers.get(BigInt(5001)), s.numbers.get(BigInt(5000 + chunk)), s.numbers.get(BigInt(5001 + chunk))) shouldBe
      (None, None, None)
    s.numbers.get(BigInt(highest)) shouldBe None
    withClue("above the highest the state names: ")(s.numbers.get(BigInt(highest + 1)) shouldBe Some(other))
  }

  it should "delete the entry at the height next to the pivot when that is the highest" taggedAs UnitTest in {
    val s = new Synced
    val other = ByteString(Array.fill[Byte](32)(0x42))
    s.numbers.put(BigInt(5001), other).and(s.appState.putSnapSyncBootstrapTarget(5001)).commit()
    s.commit()
    s.numbers.get(BigInt(5001)) shouldBe None
  }

  it should "delete nothing when the pivot is the highest height there is" taggedAs UnitTest in {
    val s = new Synced
    s.appState.putSnapSyncBootstrapTarget(5000).commit()
    s.source.indexDeletes = Vector.empty
    s.commit()
    s.source.indexDeletes shouldBe empty
  }

  // each source of "the highest height an entry may be at" is read, alone
  it should "trim to the highest of the best block, the download's header, the download's target, the pivot, the bootstrap's target and the stored header a pivot hash names" taggedAs UnitTest in {
    val other = ByteString(Array.fill[Byte](32)(0x42))
    val sources: Seq[(String, Synced => com.chipprbots.ethereum.db.dataSource.DataSourceBatchUpdate)] = Seq(
      "the best block" -> (s => s.appState.putBestBlockNumber(5003)),
      "the download's header" -> (s => s.appState.putBackfillBestHeader(5003)),
      "the download's target" -> (s => s.appState.putBackfillTarget(5003)),
      "the sync's pivot" -> (s => s.appState.putSnapSyncPivotBlock(5003)),
      "the bootstrap's target" -> (s => s.appState.putSnapSyncBootstrapTarget(5003)),
      "the header the pivot hash names" -> { s =>
        val named = s.pivot.copy(number = BlockNumber(5003), extraData = ByteString("named"))
        s.headers.put(named.hash.value, named).and(s.appState.putSnapSyncPivotHash(named.hash.value))
      }
    )
    sources.foreach { (name, set) =>
      withClue(s"$name: ") {
        val s = new Synced
        s.numbers.put(BigInt(5003), other).and(set(s)).commit()
        s.commit()
        s.numbers.get(BigInt(5003)) shouldBe None
      }
    }
  }

  it should "leave the cursors alone that are at the pivot, and take the others of the download to it" taggedAs UnitTest in {
    val atPivot = new Synced
    atPivot.appState.putBackfillBestHeader(5000).commit()
    atPivot.commit()
    withClue("a header cursor at the pivot has no hash written for it: ")(
      atPivot.appState.getBackfillBestHeaderHash() shouldBe None
    )

    val above = new Synced
    above.appState
      .putBackfillBestHeader(5200)
      .and(above.appState.putBackfillBestBody(4000))
      .and(above.appState.putBackfillBestReceipt(5100))
      .and(above.appState.putBackfillTarget(5000))
      .commit()
    above.commit()
    above.appState.getBackfillBestBody() shouldBe BigInt(4000) // below the pivot: stays
    above.appState.getBackfillBestReceipt() shouldBe BigInt(5000) // above it: taken to it
    (above.appState.getBackfillBestHeader(), above.appState.getBackfillBestHeaderHash()) shouldBe
      (BigInt(5000), Some(above.pivot.hash.value))
    withClue("a target at the pivot is as it is: ")(above.appState.getBackfillTargetHash() shouldBe None)
  }

  it should "trim the index above a checkpoint, and take the download's cursors to it, as for a pivot" taggedAs UnitTest in {
    val s = new Synced
    val other = ByteString(Array.fill[Byte](32)(0x42))
    s.numbers
      .put(BigInt(5001), other)
      .and(s.numbers.put(BigInt(5100), other))
      .and(s.appState.putSnapSyncBootstrapTarget(5100))
      .and(s.appState.putBackfillTarget(5300))
      .and(s.appState.putBackfillBestHeader(5200))
      .commit()

    s.handoff.commitCheckpoint(s.pivot, s.weights.put(s.pivot.hash.value, s.weight))

    (5001 to 5100).flatMap(n => s.numbers.get(BigInt(n))) shouldBe empty
    (s.appState.getBackfillTarget(), s.appState.getBackfillBestHeader()) shouldBe (BigInt(5000), BigInt(5000))
    s.appState.getBackfillTargetHash() shouldBe Some(s.pivot.hash.value)
  }

  it should "write a recovery that is owed as owed, over what an earlier sync left" taggedAs UnitTest in {
    val s = new Synced
    s.appState.storageRecoveryDone().and(s.appState.bytecodeRecoveryDone()).commit()

    s.commit(storage = false, code = true)

    s.appState.isStorageRecoveryDone() shouldBe false
    s.appState.isBytecodeRecoveryDone() shouldBe true

    val other = new Synced
    other.appState.storageRecoveryDone().and(other.appState.bytecodeRecoveryDone()).commit()
    other.commit(storage = true, code = false)
    other.appState.isStorageRecoveryDone() shouldBe true
    other.appState.isBytecodeRecoveryDone() shouldBe false
  }

  // B-307: the sync after an escalation took its pivot where it was to; no sync after it is bound
  it should "end the requirement that the pivot be on a branch" taggedAs UnitTest in {
    val s = new Synced
    s.appState.putPivotOnBranch(PivotOnBranch(4001, ByteString(Array.fill[Byte](32)(0x21)))).commit()
    s.commit()
    s.appState.getPivotOnBranch() shouldBe None
  }

  it should "take the scan that was owed off the books" taggedAs UnitTest in {
    val s = new Synced
    s.appState.markSnapCodeScanOwed("a repair run").commit()
    s.commit()
    s.appState.getSnapCodeScanOwed() shouldBe None
  }

  it should "keep the heal's marker on a clean decision, and remove it without one, in the same write" taggedAs UnitTest in {
    val clean = new Synced
    clean.appState.stampSnapHealInvariant().commit()
    clean.source.plain = 0
    clean.commit(clean = true) shouldBe false
    clean.appState.isSnapHealInvariantPresent() shouldBe true

    val lazyHandOff = new Synced
    lazyHandOff.appState.stampSnapHealInvariant().commit()
    lazyHandOff.source.plain = 0
    lazyHandOff.commit(clean = false) shouldBe true
    lazyHandOff.appState.isSnapHealInvariantPresent() shouldBe false
    (lazyHandOff.source.synced, lazyHandOff.source.plain) shouldBe (1, 0)

    withClue("no marker to remove: ") {
      new Synced().commit(clean = false) shouldBe false
    }
  }

  it should "write nothing when the store refuses the hand-off" taggedAs UnitTest in {
    val s = new Synced
    s.commit()
    val again = s.pivot.copy(number = BlockNumber(5001))
    an[IllegalStateException] should be thrownBy
      s.handoff.commit(again, s.weight, storageRecoveryDone = true, bytecodeRecoveryDone = true, cleanDecision = true)
    s.headers.get(again.hash.value) shouldBe None
    s.numbers.get(BigInt(5001)) shouldBe None
    s.appState.getBestBlockInfo().number shouldBe 5000
  }

  // spec 018 T334 (C9a PR4, d1a): pivot's cutoff is recorded in the hand-off's one synced write, with the done flag and
  // the state's anchor, its cursors at the pivot after the write's own cursor clamp; nothing of it when the store
  // refuses the hand-off
  it should "write pivot's history cutoff, with its cursors at the pivot, in the one synced write" taggedAs UnitTest in {
    val s = new Synced
    // a body cursor a stale run left above the pivot (no header cursor above it: the index has nothing to trim)
    s.appState.putBackfillBestBody(5200).commit()
    s.source.plain = 0
    val cutoff = com.chipprbots.ethereum.db.storage.history.HistoryCutoff(5001, s.pivot.hash.value, anchored = true)
    s.handoff.commit(
      s.pivot,
      s.weight,
      storageRecoveryDone = true,
      bytecodeRecoveryDone = true,
      cleanDecision = true,
      history = Some(s.appState.recordPivotCutoff(cutoff, 5000))
    )
    withClue("one write, synced: ")((s.source.synced, s.source.plain) shouldBe (1, 0))
    s.appState.getHistoryCutoff() shouldBe Some(cutoff)
    s.appState.isSnapSyncDone() shouldBe true
    s.appState.get(AppStateStorage.Keys.BackfillBestBody) shouldBe Some("5000")
    s.appState.get(AppStateStorage.Keys.BackfillBestReceipt) shouldBe Some("5000")

    val refused = new Synced
    refused.commit()
    val again = refused.pivot.copy(number = BlockNumber(5001))
    an[IllegalStateException] should be thrownBy refused.handoff.commit(
      again,
      refused.weight,
      storageRecoveryDone = true,
      bytecodeRecoveryDone = true,
      cleanDecision = true,
      history = Some(refused.appState.recordPivotCutoff(cutoff.copy(number = 5002), 5001))
    )
    refused.appState.getHistoryCutoff() shouldBe None
  }

  it should "write a checkpoint import's pivot cutoff last, over the cursor clamp of the same write" taggedAs UnitTest in {
    val s = new Synced
    s.appState.putBackfillBestHeader(5200).and(s.appState.putBackfillBestBody(4000)).commit()
    val cutoff = com.chipprbots.ethereum.db.storage.history.HistoryCutoff(5001, s.pivot.hash.value, anchored = true)
    s.handoff.commitCheckpoint(
      s.pivot,
      s.weights.put(s.pivot.hash.value, s.weight),
      history = Some(s.appState.recordPivotCutoff(cutoff, 5000))
    )
    s.appState.getHistoryCutoff() shouldBe Some(cutoff)
    s.appState.get(AppStateStorage.Keys.BackfillBestBody) shouldBe Some("5000")
  }

  it should "say what is missing of the window below the pivot, by the stores it reads" taggedAs UnitTest in {
    val s = new Synced
    val parent = s.pivot.copy(number = BlockNumber(4999))
    // a block that names ommers: the body of one that names none is not read (B-302)
    val child = s.pivot.copy(parentHash = parent.hash, ommersHash = BlockHash(ByteString(Array.fill[Byte](32)(7))))
    s.headers.put(child.hash.value, child).commit()

    val noParent = s.handoff.windowMissing(child, proofOfWork = false)
    noParent.header.map(_._1) shouldBe Some(BigInt(4999))

    s.headers.put(parent.hash.value, parent).commit()
    val bodiesWanted = s.handoff.windowMissing(child, proofOfWork = true)
    bodiesWanted.bodies.map(_.number.value) should contain(BigInt(5000))
    s.bodies.put(child.hash.value, BlockBody.empty).commit()
    s.handoff.windowMissing(child, proofOfWork = true).bodies.map(_.number.value) should not contain BigInt(5000)
  }

  it should "sample the rows it was built over" taggedAs UnitTest in {
    val s = new Synced
    val result = s.handoff.sample(s.hashed.root, accountsLeftOut = false)
    result.sampledAccountLeaves should be > 0
    result.sampledAccountMisses shouldBe 0
    a[com.chipprbots.ethereum.db.storage.PathHandoffSample.Stopped] should be thrownBy
      s.handoff.sample(ByteString(Array.fill[Byte](32)(3)), accountsLeftOut = false)
  }

  it should "look for the code of the accounts it sampled in the node's own code store" taggedAs UnitTest in {
    val source = new Counting
    val hashed = new HashedState
    val code = ByteString("the code of an account")
    val root = hashed.change(hashed.root)(_.saveCode(dave, code))
    val rows = new PathNodeStorage(source)
    writeState(rows, hashed.positions(root))
    val appState = new AppStateStorage(source)
    val codes = new EvmCodeStorage(source)
    val handoff = new SyncHandoff(
      new PathStateStorage(rows, appState),
      rows,
      appState,
      new BlockHeadersStorage(source),
      new BlockNumberMappingStorage(source),
      new ChainWeightStorage(source),
      new BlockBodiesStorage(source),
      codes
    )

    val before = handoff.sample(root, accountsLeftOut = false)
    before.sampledCode shouldBe 1
    withClue("the sync's store of code holds none yet: ")(before.sampledCodeAbsent shouldBe 1)

    codes.put(ByteString(com.chipprbots.ethereum.crypto.kec256(code.toArray)), code).commit()
    handoff.sample(root, accountsLeftOut = false).sampledCodeAbsent shouldBe 0
  }
