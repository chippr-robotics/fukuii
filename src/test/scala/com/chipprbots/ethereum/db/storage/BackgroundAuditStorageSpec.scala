package com.chipprbots.ethereum.db.storage

import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.NodeStorage.NodeHash
import com.chipprbots.ethereum.mpt.LeafNode
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MPTException
import com.chipprbots.ethereum.mpt.MerklePatriciaTrie.MissingRootNodeException
import com.chipprbots.ethereum.mpt.MptNode
import com.chipprbots.ethereum.mpt.MptTraversals
import com.chipprbots.ethereum.mpt.NodesKeyValueStorage
import com.chipprbots.ethereum.rlp.RLPException
import com.chipprbots.ethereum.testing.Tags.*

/** The storage primitives the background audit stands on (spec 022 T053, decisions 1, 3, 7, 8): a no-fill batch that
  * one bad entry cannot fail, the conditional repair and delete of code, and what it keeps where. (The conditional
  * repair and delete of a node are the position store's: `RepairNodeAtSpec`, `DeleteBadNodeAtSpec`.)
  */
class BackgroundAuditStorageSpec extends AnyFlatSpec with Matchers:

  private def nodeBytes(seed: Int): Array[Byte] =
    MptTraversals.encodeNode(
      LeafNode(ByteString(Array.fill[Byte](4)(seed.toByte)), ByteString(Array.fill[Byte](40)((seed + 1).toByte)))
    )

  private def hashOf(bytes: Array[Byte]): NodeHash = ByteString(kec256(bytes))

  /** Nodes by hash, their bytes as they are, with a decoded-node cache for execution. */
  private class ByHash:
    val nodes: NodeStorage = new NodeStorage(EphemDataSource())
    val store = new SerializingMptStorage(
      new ArchiveNodeStorage(nodes),
      Some(DecodedNodeCache.withOwnBudget(1024L * 1024, strongValues = true))
    )

  "multiGetOptimizedNoFill" should "answer as multiGetOptimized does, in order, on a store with no block cache" taggedAs UnitTest in {
    val source = EphemDataSource()
    val store = new NodeStorage(source)
    val a = nodeBytes(1)
    store.put(hashOf(a), a)
    val keys = Seq(hashOf(a).toArray, hashOf(nodeBytes(2)).toArray)
    val answer = source.multiGetOptimizedNoFill(store.namespace, keys)
    answer.map(_.map(_.toSeq)) shouldBe source.multiGetOptimized(store.namespace, keys).map(_.map(_.toSeq))
    answer.map(_.isDefined) shouldBe Seq(true, false)
  }

  "rawNodes" should "hand back the bytes as they are stored, and say absent" taggedAs UnitTest in {
    val b = new ByHash
    val good = nodeBytes(1)
    b.nodes.put(hashOf(good), good)

    val reads = b.store.rawNodes(Seq(hashOf(good), hashOf(nodeBytes(2))))

    reads(0).asInstanceOf[RawNodeRead.Bytes].encoded.toSeq shouldBe good.toSeq
    reads(1) shouldBe RawNodeRead.Absent
  }

  it should "reach the same read through the store and the decoded-node cache's delegator" taggedAs UnitTest in {
    val b = new ByHash
    val good = nodeBytes(1)
    b.nodes.put(hashOf(good), good)
    Seq(b.store, b.store.cachedForExecution).foreach { store =>
      store.rawNodes(Seq(hashOf(good))).head.asInstanceOf[RawNodeRead.Bytes].encoded.toSeq shouldBe good.toSeq
    }
    b.store.cachedForExecution.getClass shouldBe classOf[CachingMptStorage]
  }

  "holdsNode" should "say present for a node, absent for none, an entry that does not decode and bytes that fail keccak (B-034)" taggedAs UnitTest in {
    val good = nodeBytes(1)
    val undecodable = hashOf(nodeBytes(2))
    val missing = hashOf(nodeBytes(3))
    val wrongBytes = hashOf(nodeBytes(4))
    val store = new SerializingMptStorage(plainStore {
      case `undecodable` => throw RLPException("not a stored node")
      case `wrongBytes`  => Some(nodeBytes(5))
      case hash          => Option.when(hash == hashOf(good))(good)
    })

    store.rawNodes(Seq(undecodable)) shouldBe Seq(RawNodeRead.Undecodable)
    store.holdsNode(hashOf(good)) shouldBe true
    store.holdsNode(missing) shouldBe false
    store.holdsNode(undecodable) shouldBe false
    store.holdsNode(wrongBytes) shouldBe false
  }

  it should "hold bytes that pass keccak whether or not they decode" taggedAs UnitTest in {
    val b = new ByHash
    val good = nodeBytes(1)
    val garbage = Array[Byte](0x01, 0x02, 0x03, 0x04) // not a node, and stored under its own hash
    b.nodes.put(hashOf(good), good)
    b.nodes.put(hashOf(garbage), garbage)
    b.nodes.put(hashOf(nodeBytes(2)), nodeBytes(3)) // fails keccak

    b.store.holdsNode(hashOf(good)) shouldBe true
    b.store.holdsNode(hashOf(garbage)) shouldBe true
    b.store.holdsNode(hashOf(nodeBytes(2))) shouldBe false
    b.store.holdsNode(hashOf(nodeBytes(9))) shouldBe false
  }

  "repairCode" should "write absent code and leave valid code alone" taggedAs UnitTest in {
    val code = new EvmCodeStorage(EphemDataSource())
    val bytes = ByteString(nodeBytes(1))
    val hash = hashOf(bytes.toArray)
    code.repairCode(hash, bytes) shouldBe RepairOutcome.Written
    code.get(hash) shouldBe Some(bytes)
    code.repairCode(hash, bytes) shouldBe RepairOutcome.AlreadyValid
  }

  it should "overwrite code that fails its hash, and evict it from the execution caches" taggedAs UnitTest in {
    val code = new EvmCodeStorage(EphemDataSource())
    val bytes = ByteString(nodeBytes(1))
    val hash = hashOf(bytes.toArray)
    val corrupt = ByteString(nodeBytes(2) ++ nodeBytes(2))
    code.put(hash, corrupt).commit()
    code.getForExecution(hash) shouldBe None // a read refuses it (H3), so it is put in the caches directly
    code.cacheForExecution(hash, corrupt)
    code.getForExecution(hash) shouldBe Some(corrupt) // the execution caches now remember it
    code.getSizeForExecution(hash) shouldBe Some(corrupt.length)

    code.repairCode(hash, bytes) shouldBe RepairOutcome.Written

    code.get(hash) shouldBe Some(bytes)
    code.getForExecution(hash) shouldBe Some(bytes)
    code.getSizeForExecution(hash) shouldBe Some(bytes.length)
  }

  it should "refuse bytes that do not hash to the key" taggedAs UnitTest in {
    val code = new EvmCodeStorage(EphemDataSource())
    val hash = hashOf(nodeBytes(1))
    code.repairCode(hash, ByteString(nodeBytes(2))) shouldBe RepairOutcome.Rejected
    code.get(hash) shouldBe None
  }

  "multiGetNoFill on code" should "give one result per hash, in order" taggedAs UnitTest in {
    val code = new EvmCodeStorage(EphemDataSource())
    val bytes = ByteString(nodeBytes(1))
    code.put(hashOf(bytes.toArray), bytes).commit()
    code.multiGetNoFill(Seq(hashOf(nodeBytes(2)), hashOf(bytes.toArray))) shouldBe Seq(None, Some(bytes))
  }

  "The audit's cursors" should "live in the progress namespace as raw bytes, and not break what reads that namespace" taggedAs UnitTest in {
    val store = new SnapSyncProgressStorage(EphemDataSource())
    store.readAuditCursors() shouldBe None
    store.writeAuditCursors(Array[Byte](0, 1, 2, -1))
    store.readAuditCursors().get.toSeq shouldBe Seq[Byte](0, 1, 2, -1)
    store.writeAccountCursors(ByteString(Array.fill[Byte](32)(9)), 7L, Map.empty)

    noException should be thrownBy store.clearAll() // it decoded every value in the namespace as JSON

    store.writeAuditCursors(Array[Byte](3))
    store.clearAuditCursors()
    store.readAuditCursors() shouldBe None
  }

  "isSnapAuditOwed" should "owe nothing on a node that never finished SNAP or a checkpoint" taggedAs UnitTest in {
    val app = new AppStateStorage(EphemDataSource())
    app.isSnapAuditOwed() shouldBe false
    app.putSnapSyncPivotBlock(5).commit() // SNAP started, not finished
    app.isSnapAuditOwed() shouldBe false
  }

  it should "owe one clean pass per pivot" taggedAs UnitTest in {
    val app = new AppStateStorage(EphemDataSource())
    app.putSnapSyncPivotBlock(5).and(app.snapSyncDone()).commit()
    app.isSnapAuditOwed() shouldBe true
    app.recoveryDone().and(app.putSnapAuditCleanAnchor(app.snapAuditAnchor())).commit()
    app.isSnapAuditOwed() shouldBe false
    app.putSnapSyncPivotBlock(6).commit() // a later SNAP cycle
    app.isSnapAuditOwed() shouldBe true
  }

  it should "owe one on a checkpoint-synced node, which has done flags and no pivot" taggedAs UnitTest in {
    val app = new AppStateStorage(EphemDataSource())
    app.snapSyncDone().commit()
    app.snapAuditAnchor() shouldBe AppStateStorage.AuditNoPivot
    app.isSnapAuditOwed() shouldBe true
    app.recoveryDone().and(app.putSnapAuditCleanAnchor(app.snapAuditAnchor())).commit()
    app.isSnapAuditOwed() shouldBe false
  }

  // decision 14: a flag only that arm reads, with the scan skipped for the audit. Nothing else would pay it.
  it should "owe a pass while a recovery flag is down, with the anchor matching" taggedAs UnitTest in {
    val app = new AppStateStorage(EphemDataSource())
    app.putSnapSyncPivotBlock(5).and(app.snapSyncDone()).commit()
    app.recoveryDone().and(app.putSnapAuditCleanAnchor(app.snapAuditAnchor())).commit()
    app.isSnapAuditOwed() shouldBe false
    app.clearBytecodeRecoveryDone().commit()
    app.isSnapAuditOwed() shouldBe true
    app.recoveryDone().commit()
    app.clearStorageRecoveryDone().commit()
    app.isSnapAuditOwed() shouldBe true
  }

  // ---- decision 15 ---------------------------------------------------------------------------------------------------

  private val reachedByRoot: () => Boolean = () => true

  "deleteBadCode" should "delete code that fails its hash and evict it, and keep code that passes" taggedAs UnitTest in {
    val code = new EvmCodeStorage(EphemDataSource())
    val bytes = ByteString(nodeBytes(1))
    val hash = hashOf(bytes.toArray)

    code.put(hash, bytes).commit()
    code.deleteBadCode(hash, reachedByRoot) shouldBe BadEntryDelete.NoLongerBad
    code.get(hash) shouldBe Some(bytes)

    val corrupt = ByteString(nodeBytes(2))
    code.put(hash, corrupt).commit()
    code.getForExecution(hash) // the cache now remembers the good bytes or the bad: either way it must forget them
    code.deleteBadCode(hash, () => false) shouldBe BadEntryDelete.NotReached
    code.get(hash) shouldBe Some(corrupt)

    code.deleteBadCode(hash, reachedByRoot) shouldBe BadEntryDelete.Deleted
    code.get(hash) shouldBe None
    code.getForExecution(hash) shouldBe None
    code.deleteBadCode(hash, reachedByRoot) shouldBe BadEntryDelete.NoLongerBad
  }

  "The audit's record of bad entries" should "keep its own key beside the cursors" taggedAs UnitTest in {
    val store = new SnapSyncProgressStorage(EphemDataSource())
    store.readAuditBadEntries() shouldBe None
    store.writeAuditBadEntries(Array[Byte](5))
    store.writeAuditCursors(Array[Byte](6))
    store.clearAuditCursors()
    store.readAuditBadEntries().get.toSeq shouldBe Seq[Byte](5)
    noException should be thrownBy store.clearAll()
  }

  // ---- the review round: what a clean anchor is worth ----------------------------------------------------------------

  private def anchored(pivot: Option[Int]): (AppStateStorage, SnapSyncProgressStorage) =
    val source = EphemDataSource()
    val app = new AppStateStorage(source)
    val progress = new SnapSyncProgressStorage(source)
    pivot.foreach(p => app.putSnapSyncPivotBlock(p).commit())
    app.snapSyncDone().commit()
    app.recoveryDone().and(app.putSnapAuditCleanAnchor(app.snapAuditAnchor())).commit()
    progress.writeAuditCursors(Array[Byte](1))
    progress.writeAuditBadEntries(Array[Byte](2))
    app.isSnapAuditOwed() shouldBe false
    (app, progress)

  private def owesAWholePass(app: AppStateStorage, progress: SnapSyncProgressStorage): Unit =
    app.getSnapAuditCleanAnchor() shouldBe None
    app.isSnapAuditOwed() shouldBe true
    withClue("and not the rest of a pass over the state this replaced: ") {
      progress.readAuditCursors() shouldBe None
      progress.readAuditBadEntries() shouldBe None
    }

  "The clean anchor" should "go with the done flag, so a re-SNAP on the same pivot owes a pass" taggedAs UnitTest in {
    val (app, progress) = anchored(Some(5))
    app.clearSnapSyncDone().commit()
    app.snapSyncDone().commit() // the same pivot again
    owesAWholePass(app, progress)
  }

  it should "go at a checkpoint import, whose anchor is the same every time" taggedAs UnitTest in {
    val (app, progress) = anchored(None)
    app.beginCheckpointImport(ByteString(Array.fill[Byte](32)(1)), 1L).commit()
    app.endCheckpointImport().commit()
    owesAWholePass(app, progress)
  }

  // ---- the review round: a read error is not a bad node ---------------------------------------------------------------

  final private class FailingDisk extends RuntimeException("the disk")

  /** A store with no raw read of its own, so it has the default, and whose `get` is `read`. */
  private def plainStore(read: NodeHash => Option[Array[Byte]]): NodesKeyValueStorage =
    new NodesKeyValueStorage:
      override def get(key: NodeHash): Option[Array[Byte]] = read(key)
      override def update(toRemove: Seq[NodeHash], toUpsert: Seq[(NodeHash, Array[Byte])]): NodesKeyValueStorage = this
      override def persist(): Unit = ()

  private def plainMpt(read: Array[Byte] => MptNode): MptStorage =
    new MptStorage:
      override def get(nodeId: Array[Byte]): MptNode = read(nodeId)
      override def updateNodesInStorage(newRoot: Option[MptNode], toRemove: Seq[MptNode]): Option[MptNode] = newRoot
      override def persist(): Unit = ()

  private val anyHash: NodeHash = hashOf(nodeBytes(9))

  "NodesKeyValueStorage's default raw read" should "let a read error through: a disk error must not read as a bad node" taggedAs UnitTest in {
    a[FailingDisk] should be thrownBy plainStore(_ => throw new FailingDisk).multiGetRaw(Seq(anyHash))
  }

  it should "call bytes that do not decode undecodable, that entry alone" taggedAs UnitTest in {
    val good = nodeBytes(1)
    val store = plainStore(hash => if hash == anyHash then throw RLPException("not a stored node") else Some(good))
    val reads = store.multiGetRaw(Seq(anyHash, hashOf(good)))
    reads(0) shouldBe RawNodeRead.Undecodable
    reads(1).asInstanceOf[RawNodeRead.Bytes].encoded.toSeq shouldBe good.toSeq
  }

  "MptStorage's default raw read" should "let a read error through, and tell absent from bad" taggedAs UnitTest in {
    a[FailingDisk] should be thrownBy plainMpt(_ => throw new FailingDisk).rawNodes(Seq(anyHash))
    plainMpt(_ => throw new MissingRootNodeException(anyHash)).rawNodes(Seq(anyHash)) shouldBe Seq(RawNodeRead.Absent)
    plainMpt(_ => throw new MPTException("Invalid Node")).rawNodes(Seq(anyHash)) shouldBe Seq(RawNodeRead.Undecodable)
    plainMpt(_ => throw RLPException("not rlp")).rawNodes(Seq(anyHash)) shouldBe Seq(RawNodeRead.Undecodable)
  }

  // ---- the review round: the last look before a delete ---------------------------------------------------------------

  // What writes code on demand takes no lock, so good code can land in the middle of a delete.
  "A delete of code" should "stop if good bytes land while it asks whether the root needs them" taggedAs UnitTest in {
    val code = new EvmCodeStorage(EphemDataSource())
    val bytes = ByteString(nodeBytes(1))
    val hash = hashOf(bytes.toArray)
    code.put(hash, ByteString(nodeBytes(2))).commit()
    val outcome = code.deleteBadCode(
      hash,
      () =>
        code.put(hash, bytes).commit()
        true
    )
    outcome shouldBe BadEntryDelete.NoLongerBad
    code.get(hash) shouldBe Some(bytes)
  }
