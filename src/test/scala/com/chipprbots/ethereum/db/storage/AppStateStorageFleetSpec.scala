package com.chipprbots.ethereum.db.storage

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.DataUpdate
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.testing.Tags.*

/** The durable fence of spec 023 (T062, B-824): `fleet.fenced` set and cleared in one synced write each, and read back
  * by a second storage over the same data source, as a restart reads it.
  */
class AppStateStorageFleetSpec extends AnyFlatSpec with Matchers:

  // counts the synced writes: each of the marker's writes is one
  private class SyncCounting extends EphemDataSource(Map.empty):
    var synced = 0
    override def updateSync(dataSourceUpdates: Seq[DataUpdate]): Unit =
      synced += 1
      update(dataSourceUpdates)

  "AppStateStorage's fence marker" should "be absent on a new datadir" taggedAs (UnitTest, DatabaseTest) in {
    val storage = new AppStateStorage(EphemDataSource())
    storage.isFenced() shouldBe false
    storage.fencedAt() shouldBe None
  }

  it should "say when it was set, and be gone once cleared" taggedAs (UnitTest, DatabaseTest) in {
    val storage = new AppStateStorage(EphemDataSource())
    storage.setFenced(1765500000123L)
    storage.isFenced() shouldBe true
    storage.fencedAt() shouldBe Some(1765500000123L)
    storage.clearFenced()
    storage.isFenced() shouldBe false
    storage.fencedAt() shouldBe None
  }

  it should "survive a second storage over the same data source (a restart)" taggedAs (
    UnitTest,
    DatabaseTest
  ) in {
    val source = EphemDataSource()
    new AppStateStorage(source).setFenced(42L)
    val reopened = new AppStateStorage(source)
    reopened.isFenced() shouldBe true
    reopened.fencedAt() shouldBe Some(42L)
    reopened.clearFenced()
    new AppStateStorage(source).isFenced() shouldBe false
  }

  it should "write the marker with a synced write, and touch no other key" taggedAs (UnitTest, DatabaseTest) in {
    val source = new SyncCounting
    val storage = new AppStateStorage(source)
    storage.putFleetRole("ingest").commitSync()
    val before = source.synced
    storage.setFenced(7L)
    source.synced shouldBe before + 1
    storage.clearFenced()
    source.synced shouldBe before + 2
    storage.getFleetRole() shouldBe Some("ingest")
  }

  it should "leave a datadir with no marker as it is when cleared" taggedAs (UnitTest, DatabaseTest) in {
    val storage = new AppStateStorage(EphemDataSource())
    storage.clearFenced()
    storage.isFenced() shouldBe false
  }
