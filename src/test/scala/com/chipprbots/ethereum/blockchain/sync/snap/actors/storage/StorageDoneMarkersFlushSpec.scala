package com.chipprbots.ethereum.blockchain.sync.snap.actors.storage

import org.apache.pekko.actor.testkit.typed.scaladsl.TestInbox
import org.apache.pekko.util.ByteString

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.snap.actors.StorageRangeCoordinator
import com.chipprbots.ethereum.blockchain.sync.snap.actors.StorageRangeCoordinator.DoneMarkersFailed
import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.FlatSlotStorage
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** An in-memory store whose writes can be made to fail, to drive a real marker commit failure (the technique of
  * `StorageRangeCoordinatorSpec`'s `MarkerWatchDataSource`, which covers the core's failure arm).
  */
final private class FailingMarkerWritesDataSource extends EphemDataSource(Map.empty):
  @volatile var failWrites: Boolean = false
  override def update(dataSourceUpdates: Seq[DataUpdate]): Unit =
    if failWrites then throw new java.io.IOException("synthetic write failure")
    else super.update(dataSourceUpdates)

/** The failure arms of `StorageDoneMarkers.flushDoneMarkers` (spec 016 C-S3, T068), on the
  * `StubStorageDoneMarkersState` of `StorageDoneMarkersSpec`: a marker is never written without its trie nodes, and a
  * commit that throws reaches `self` as `DoneMarkersFailed`, never as written.
  */
class StorageDoneMarkersFlushSpec extends AnyFlatSpec with Matchers:

  private val AccountA = ByteString(Array.fill[Byte](32)(0x0a))
  private val RootA = ByteString(Array.fill[Byte](32)(0x1a))

  private def module(
      self: TestInbox[StorageRangeCoordinator.Command],
      store: FlatSlotStorage
  ): StubStorageDoneMarkersState & StorageDoneMarkers =
    new StubStorageDoneMarkersState(self.ref, store, true) with StorageDoneMarkers

  "StorageDoneMarkers.flushDoneMarkers" should "submit nothing when the trie nodes cannot be written" taggedAs UnitTest in {
    val self = TestInbox[StorageRangeCoordinator.Command]()
    val m = module(self, new FlatSlotStorage(EphemDataSource()))
    m.stageDoneMarker(AccountA, RootA)
    m.onTrieFlush = () => throw new java.io.IOException("synthetic node write failure")
    an[java.io.IOException] should be thrownBy m.flushDoneMarkers()

    m.pendingDoneMarkers.toSeq shouldBe Seq(AccountA -> RootA)
    m.inFlightMarkerBatches shouldBe 0
    m.storageDoneStorage.exists(_.isDone(AccountA, RootA)) shouldBe false
    self.hasMessages shouldBe false
  }

  it should "report a failed commit to self as DoneMarkersFailed, not as written" taggedAs UnitTest in {
    val self = TestInbox[StorageRangeCoordinator.Command]()
    val ds = new FailingMarkerWritesDataSource
    val m = module(self, new FlatSlotStorage(ds))
    m.stageDoneMarker(AccountA, RootA)
    ds.failWrites = true
    m.flushDoneMarkers()
    ds.failWrites = false

    // The batch was handed off: it counts as in flight until the core's arm runs.
    m.trieFlushes shouldBe 1
    m.markerBatchSeq shouldBe 1L
    m.inFlightMarkerBatches shouldBe 1
    m.pendingDoneMarkers shouldBe empty
    m.storageDoneStorage.exists(_.isDone(AccountA, RootA)) shouldBe false
    self.receiveAll() shouldBe Seq(DoneMarkersFailed(1, "synthetic write failure"))
  }
