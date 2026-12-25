package com.chipprbots.ethereum.blockchain.checkpoint

import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.actor.testkit.typed.scaladsl.FishingOutcomes
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.testkit.typed.scaladsl.TestProbe
import org.apache.pekko.actor.typed.ActorRef
import org.apache.pekko.actor.typed.scaladsl.adapter.*
import org.apache.pekko.util.ByteString

import scala.collection.mutable
import scala.concurrent.duration.*

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpecLike
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.blockchain.checkpoint.CheckpointImporterSpec.FixedDataSource
import com.chipprbots.ethereum.blockchain.checkpoint.CheckpointImporterSpec.FixedPruningMode
import com.chipprbots.ethereum.blockchain.sync.EphemBlockchainTestSetup
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPRequestTracker
import com.chipprbots.ethereum.blockchain.sync.snap.SNAPSyncController
import com.chipprbots.ethereum.blockchain.sync.snap.actors.HealingTrieFixtures
import com.chipprbots.ethereum.blockchain.sync.snap.actors.PathHealPresenceFixtures
import com.chipprbots.ethereum.blockchain.sync.snap.actors.TrieNodeHealingCoordinator
import com.chipprbots.ethereum.blockchain.sync.snap.actors.healing.HealRequestFixtures.Op
import com.chipprbots.ethereum.blockchain.sync.snap.actors.healing.HealRequestFixtures.ScriptedPeer
import com.chipprbots.ethereum.blockchain.sync.snap.heal.HealInvariant
import com.chipprbots.ethereum.blockchain.sync.snap.heal.HealInvariant.AtSnapStart
import com.chipprbots.ethereum.db.components.HashLayoutStorages
import com.chipprbots.ethereum.db.components.Storages.DefaultStorages
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.db.storage.AppStateStorage.Keys
import com.chipprbots.ethereum.db.storage.Namespaces
import com.chipprbots.ethereum.db.storage.PathNodeStorage
import com.chipprbots.ethereum.db.storage.StateStorage
import com.chipprbots.ethereum.db.storage.pruning.ArchivePruning
import com.chipprbots.ethereum.domain.BlockchainWriter
import com.chipprbots.ethereum.domain.TrieRoot
import com.chipprbots.ethereum.testing.PeerTestHelpers
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** spec 022 T041: an interrupted checkpoint import falls through to SNAP on the same datadir (`SyncController`). The
  * importer writes parent-first and checks the CRC only at the end, so what it leaves is a present root over absent
  * children, and nothing but the `checkpoint.import.inProgress` key says so. That key, and what SNAP does with it, is
  * what these cases are about.
  */
class CheckpointImportInterruptSpec
    extends ScalaTestWithActorTestKit()
    with AnyFlatSpecLike
    with Matchers
    with EitherValues:

  implicit private val actorTestKit: org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit = testKit

  private val AppNs = Namespaces.AppStateNamespace
  private val NodeNs = Namespaces.NodeNamespace

  private def key(k: String): ByteString = ByteString(k.getBytes("UTF-8"))

  final private class Recording extends EphemDataSource(Map.empty):
    val batches: mutable.ArrayBuffer[(Boolean, Seq[Op])] = mutable.ArrayBuffer.empty
    override def update(updates: Seq[DataUpdate]): Unit =
      batches += ((false, updates.flatMap(Op.of)))
      super.update(updates)
    override def updateSync(updates: Seq[DataUpdate]): Unit =
      batches += ((true, updates.flatMap(Op.of)))
      super.update(updates)

  /** A datadir this binary created, over a recording source, under archive pruning (nodes write straight through). */
  private class Datadir extends EphemBlockchainTestSetup:
    val source = new Recording
    val store: FixedDataSource & LocalPruningConfigBuilder & (FixedPruningMode & DefaultStorages) =
      new com.chipprbots.ethereum.db.components.EphemDataSourceComponent
        with CheckpointImporterSpec.FixedDataSource(source)
        with LocalPruningConfigBuilder
        with CheckpointImporterSpec.FixedPruningMode(ArchivePruning)
        with HashLayoutStorages
        with com.chipprbots.ethereum.TestInstanceConfigProvider
    val appState: AppStateStorage = store.storages.appStateStorage
    val stateTries: StateStorage = store.storages.stateStorage
    appState.markDatadirCreatedUnderInvariant().commit()
    source.batches.clear()

    def importerTrusting(t: CheckpointImporter.Trust, retryRefused: Boolean = false): CheckpointImporter =
      new CheckpointImporter(
        BlockchainWriter(store.storages),
        stateTries,
        store.storages.evmCodeStorage,
        appState,
        t,
        retryRefused = retryRefused
      )
    val importer: CheckpointImporter = importerTrusting(trust)

    def holds(hash: ByteString): Boolean =
      try
        stateTries.getBackingStorage(0).get(hash.toArray)
        true
      catch case _: Exception => false

  // One account (its leaf is the account trie's root) and its storage trie: a branch over two leaves.
  private val trie = PathHealPresenceFixtures.storageTrieOld()
  private val chainId = 61L
  // Pre-order, as the exporter writes it: each node before anything below it, the storage trie after its account.
  private val parentFirst = Seq("root", "sRoot", "sLeaf0", "sLeaf1")

  private val (header, archiveBytes) = CheckpointV2TestKit.archive(
    chainId,
    Fixtures.Blocks.Block3125369.header.copy(stateRoot = TrieRoot(trie.root.hash)),
    BigInt(1),
    parentFirst.map(l => trie(l).encoded.toArray),
    Nil
  )

  /** What the node trusts the archive by: its chain id, the genesis its window names, and its block. */
  private val trust = CheckpointImporter.Trust(
    chainId,
    header.genesisHash,
    BigInt(131072),
    None,
    Some(header.blockHeader.hash.value)
  )

  private def archive: Array[Byte] = archiveBytes.clone()

  /** The archive cut off part of the way through its entries, as a connection or a process dies: the last node entry (a
    * tag and a length, 5 bytes, and the node) is as long as what is cut, with the end tag and the CRC, so the cut falls
    * inside the fourth node, after its tag and length.
    */
  private def truncated: Array[Byte] =
    val whole = archive
    val tail = parentFirst.drop(3).map(l => trie(l).encoded.length + 5).sum
    whole.take(whole.length - tail)

  private def importFrom(d: Datadir, bytes: Array[Byte]) =
    d.importer.importFromStream(new ByteArrayInputStream(bytes))

  "CheckpointImporter" should "set the import key, synced, before it writes the first node" taggedAs UnitTest in new Datadir:
    importFrom(this, truncated).isLeft shouldBe true
    val writes = source.batches.toSeq
    val firstNode: Int = writes.indexWhere(_._2.exists(_.namespace == NodeNs))
    val keyWrite: Int =
      writes.indexWhere(_._2.contains(Op(AppNs, delete = false, key(Keys.CheckpointImportInProgress))))
    withClue(s"writes: $writes: ") {
      firstNode should be >= 0
      keyWrite should be >= 0
      keyWrite should be < firstNode
      writes(keyWrite)._1 shouldBe true
    }

  it should "leave the key, naming the root, when the stream is cut off, over a partially written root" taggedAs UnitTest in new Datadir:
    importFrom(this, truncated).isLeft shouldBe true
    appState.getCheckpointImportInProgress().map(_.takeWhile(_ != ':')) shouldBe
      Some(trie.root.hash.toArray.map("%02x".format(_)).mkString)
    withClue("what it wrote stays, a present root over absent children: ") {
      holds(trie.root.hash) shouldBe true
      holds(trie("sLeaf1").hash) shouldBe false
    }
    appState.isSnapSyncDone() shouldBe false

  it should "leave the key when the CRC does not check, nameless: a failed checksum is not recorded (B-384)" taggedAs UnitTest in new Datadir:
    val bad = archive
    bad(bad.length - 1) = (bad(bad.length - 1) ^ 0xff).toByte
    importFrom(this, bad).isLeft shouldBe true
    appState.getCheckpointImportInProgress() shouldBe defined
    appState.getCheckpointImportArchive() shouldBe None
    appState.getRefusedCheckpointArchives() shouldBe empty
    appState.isSnapSyncDone() shouldBe false

  it should "clear the key on CRC success, in the one synced batch that writes the done flags" taggedAs UnitTest in new Datadir:
    importFrom(this, archive).isRight shouldBe true
    appState.getCheckpointImportInProgress() shouldBe None
    appState.isSnapSyncDone() shouldBe true
    val flags: Seq[(Boolean, Seq[Op])] =
      source.batches.toSeq.filter(_._2.contains(Op(AppNs, delete = false, key(Keys.SnapSyncDone))))
    flags.size shouldBe 1
    flags.head._1 shouldBe true
    flags.head._2 should contain(Op(AppNs, delete = true, key(Keys.CheckpointImportInProgress)))

  it should "take a marker away in the write that sets the key: an import on a marked datadir leaves it pre-invariant, however it ends" taggedAs UnitTest in new Datadir:
    appState.stampSnapHealInvariant().commit()
    source.batches.clear()
    importFrom(this, truncated).isLeft shouldBe true
    val keyWrite: Option[(Boolean, Seq[Op])] =
      source.batches.toSeq.find(_._2.contains(Op(AppNs, delete = false, key(Keys.CheckpointImportInProgress))))
    keyWrite.map(_._2.toSet) shouldBe Some(
      Set(
        Op(AppNs, delete = false, key(Keys.CheckpointImportInProgress)),
        Op(AppNs, delete = true, key(Keys.SnapHealInvariant)),
        // The state is being replaced, on an anchor every checkpoint import shares, so the audit's claim on it goes too.
        Op(AppNs, delete = true, key(Keys.SnapAuditCleanAnchor)),
        // #1692: the archive holds each node once, so counts are too low where a subtree is shared. Pruning stops
        // deleting by count, in the write that precedes the first node.
        Op(AppNs, delete = true, key(Keys.RefCountsExact)),
        // #1654: the importer stores the archive's weight for the checkpoint block, trusted and not derived from
        // genesis, so the chain-weight marker goes in the same write.
        Op(AppNs, delete = true, key(Keys.ChainWeightInvariant)),
        Op(Namespaces.SnapSyncProgressNamespace, delete = true, key("snap.heal.auditCursors")),
        Op(Namespaces.SnapSyncProgressNamespace, delete = true, key("snap.heal.auditBadEntries"))
      )
    )
    appState.hasSnapHealInvariant() shouldBe false

    withClue("and it stays away when the retry succeeds: the done flags vouch for that root, not for this datadir: ") {
      // the cut-off file has the same header block, so it is the same archive. A cut-off stream is not the archive's
      // content (B-384): it is not recorded as refused, so the retry needs no flag
      appState.getRefusedCheckpointArchives() shouldBe empty
      importFrom(this, archive).isRight shouldBe true
      appState.hasSnapHealInvariant() shouldBe false
      appState.getCheckpointImportInProgress() shouldBe None
    }

  it should "put the count stamp back in the done-flags write when it stood and the import succeeds (B-377)" taggedAs UnitTest in new Datadir:
    appState.markDatadirCreated(countsExact = true).commitSync()
    source.batches.clear()
    importFrom(this, archive).isRight shouldBe true
    appState.hasRefCountsExact() shouldBe true
    val keyWrite: Option[(Boolean, Seq[Op])] =
      source.batches.toSeq.find(_._2.contains(Op(AppNs, delete = false, key(Keys.CheckpointImportInProgress))))
    keyWrite.exists(_._2.contains(Op(AppNs, delete = true, key(Keys.RefCountsExact)))) shouldBe true
    val flags: Seq[(Boolean, Seq[Op])] =
      source.batches.toSeq.filter(_._2.contains(Op(AppNs, delete = false, key(Keys.SnapSyncDone))))
    flags.size shouldBe 1
    flags.head._1 shouldBe true
    flags.head._2 should contain(Op(AppNs, delete = false, key(Keys.RefCountsExact)))

  it should "never hold the count stamp over an interrupted import, nor restore it on the retry (B-377)" taggedAs UnitTest in new Datadir:
    appState.markDatadirCreated(countsExact = true).commitSync()
    importFrom(this, truncated).isLeft shouldBe true
    appState.hasRefCountsExact() shouldBe false
    // the cut-off nodes are in the store: a retry would count them twice, so the stamp stays away
    importFrom(this, archive).isRight shouldBe true
    appState.hasRefCountsExact() shouldBe false

  it should "not set the count stamp when it was absent before the import (B-377)" taggedAs UnitTest in new Datadir:
    importFrom(this, archive).isRight shouldBe true
    appState.hasRefCountsExact() shouldBe false

  it should "keep a marker when nothing was going to be written: a bad header, or another chain's archive" taggedAs UnitTest in new Datadir:
    appState.stampSnapHealInvariant().commit()
    importFrom(this, Array[Byte](1, 2, 3)).isLeft shouldBe true
    importerTrusting(trust.copy(chainId = chainId + 1))
      .importFromStream(new ByteArrayInputStream(archive))
      .isLeft shouldBe
      true
    appState.hasSnapHealInvariant() shouldBe true
    appState.getCheckpointImportInProgress() shouldBe None

  "SNAP after an interrupted import" should "count the datadir as pre-invariant, with nothing else in it to say so (T041)" taggedAs UnitTest in new Datadir:
    importFrom(this, truncated).isLeft shouldBe true
    withClue("no sync key was written: only the import key tells this datadir from an empty one: ") {
      appState.getSnapSyncPivotBlock() shouldBe None
      appState.getBestBlockNumber() shouldBe 0
    }
    HealInvariant.atSnapStart(appState, None, canHold = true) shouldBe a[AtSnapStart.PreInvariant]
    appState.hasSnapHealInvariant() shouldBe false

  it should "not trust the partially written root: a walk finds what is under it, fetches it, and only then completes (T041)" taggedAs UnitTest in new Datadir:
    importFrom(this, truncated).isLeft shouldBe true
    holds(trie.root.hash) shouldBe true
    val peer = new ScriptedPeer(testKit)
    peer.serveFrom.set(Some(trie.served))
    val controller: TestProbe[SNAPSyncController.Command] = createTestProbe[SNAPSyncController.Command]()
    val cleanRoot = new AtomicReference[ByteString]()
    // What the import left, at its positions: on the unified layout the importer's sink puts it there itself.
    val positions: PathNodeStorage = HealingTrieFixtures.positionsOf(
      stateTries.getBackingStorage(header.blockHeader.number.value),
      trie.root.hash
    )
    val coordinator: ActorRef[TrieNodeHealingCoordinator.Command] = HealingTrieFixtures.spawnCoordinator(
      stateRoot = trie.root.hash,
      networkPeerManager = peer.ref,
      requestTracker =
        new SNAPRequestTracker()(using CheckpointImportInterruptSpec.this.system.classicSystem.scheduler),
      pathNodeStorageOpt = Some(positions),
      batchSize = 16,
      snapSyncController = controller.ref,
      movingRootDeltaHeal = true,
      cleanWalkRoot = Some(cleanRoot)
    )
    peer.coordinator.set(coordinator)
    coordinator ! TrieNodeHealingCoordinator.StartTrieNodeHealing(trie.root.hash)
    coordinator ! TrieNodeHealingCoordinator.HealingPeerAvailable(
      PeerTestHelpers.createTestPeer("import-peer", createTestProbe[Any]().ref.toClassic)
    )
    controller.fishForMessage(30.seconds) {
      case SNAPSyncController.StateHealingComplete => FishingOutcomes.complete
      case _                                       => FishingOutcomes.continueAndIgnore
    }
    withClue("it asked for what the import never wrote: ")(peer.autoRequests should not be empty)
    trie.nodes.foreach(n => withClue(s"${n.label}: ")(HealingTrieFixtures.holdsNode(positions, n.hash) shouldBe true))
    withClue("that clean walk is what may stamp the marker: ")(cleanRoot.get() shouldBe trie.root.hash)
    testKit.stop(coordinator)
    testKit.stop(peer.ref)
