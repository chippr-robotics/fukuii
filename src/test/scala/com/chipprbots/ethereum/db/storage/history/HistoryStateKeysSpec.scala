package com.chipprbots.ethereum.db.storage.history

import org.apache.pekko.util.ByteString

import scala.concurrent.duration.*

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.AppStateStorage
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 C9a PR5: the AppState keys of the prune (`history.prune.cursor`, `history.compaction.pending`,
  * `history.txindex.tail`, `history.earliest` with its hash) and the settings (`history.transactions`,
  * `history.prune.compaction-pause`) that are read only together with the code that reads them.
  */
class HistoryStateKeysSpec extends AnyFlatSpec with Matchers:

  private def appState = new AppStateStorage(EphemDataSource())
  private val hash = ByteString(Array.tabulate[Byte](32)(_.toByte))

  behavior of "history.earliest"

  it should "carry the hash of the block a prune ran to, behind the number, and read as the number as before" taggedAs UnitTest in {
    val s = appState
    s.getHistoryEarliest() shouldBe None
    s.getHistoryEarliestHash() shouldBe None
    s.getHistoryPrunedTo() shouldBe None
    // a marker with no hash (a backfill's, a checkpoint import's): where history is held from, no record of a prune
    s.putHistoryEarliest(BigInt(77)).commit()
    s.getHistoryEarliest() shouldBe Some(BigInt(77))
    s.getHistoryEarliestHash() shouldBe None
    s.getHistoryPrunedTo() shouldBe None
    // the prune's: number and hash
    s.putHistoryEarliest(BigInt(500), hash).commit()
    s.getHistoryEarliest() shouldBe Some(BigInt(500))
    s.getHistoryEarliestHash() shouldBe Some(hash)
    s.getHistoryPrunedTo() shouldBe Some(BigInt(500))
    s.historyRange.refresh().lowestHeld shouldBe BigInt(500).min(s.historyRange.current.lowestHeld)
  }

  it should "refuse a hash that is not 32 bytes" taggedAs UnitTest in {
    an[IllegalArgumentException] should be thrownBy appState.putHistoryEarliest(BigInt(5), ByteString(1, 2, 3))
  }

  behavior of "the prune's cursor, the compaction's marker and the index tail"

  it should "round-trip, and refuse a cursor below 1: the genesis body is never pruned" taggedAs UnitTest in {
    val s = appState
    s.getHistoryPruneCursor() shouldBe None
    s.putHistoryPruneCursor(BigInt(9)).commit()
    s.getHistoryPruneCursor() shouldBe Some(BigInt(9))
    s.removeHistoryPruneCursor().commit()
    s.getHistoryPruneCursor() shouldBe None
    an[IllegalArgumentException] should be thrownBy s.putHistoryPruneCursor(BigInt(0))
    s.putHistoryCompactionPending(CompactionSlice(2, 255)).commit()
    s.getHistoryCompactionPending() shouldBe Some(CompactionSlice(2, 255))
    s.removeHistoryCompactionPending().commit()
    s.getHistoryCompactionPending() shouldBe None
    s.putHistoryTxIndexTail(BigInt(0)).commit()
    s.getHistoryTxIndexTail() shouldBe Some(BigInt(0))
    s.removeHistoryTxIndexTail().commit()
    s.getHistoryTxIndexTail() shouldBe None
  }

  it should "survive the clear of an escalation: none of them is a key the clear removes (V-W5)" taggedAs UnitTest in {
    val s = appState
    s.putHistoryPruneCursor(BigInt(9))
      .and(s.putHistoryCompactionPending(CompactionSlice.First))
      .and(s.putHistoryTxIndexTail(BigInt(4)))
      .and(s.putHistoryEarliest(BigInt(500), hash))
      .commit()
    s.stateClearBatch(hash, 1L, None).commit()
    s.getHistoryPruneCursor() shouldBe Some(BigInt(9))
    s.getHistoryCompactionPending() shouldBe Some(CompactionSlice.First)
    s.getHistoryTxIndexTail() shouldBe Some(BigInt(4))
    s.getHistoryEarliest() shouldBe Some(BigInt(500))
  }

  it should "name a stored value that cannot be read, and not guess" taggedAs UnitTest in {
    an[IllegalStateException] should be thrownBy CompactionSlice.decode("2")
    an[IllegalStateException] should be thrownBy CompactionSlice.decode("9:9")
    CompactionSlice.decode("1:43") shouldBe CompactionSlice(1, 43)
    CompactionSlice(1, 43).encode shouldBe "1:43"
    CompactionSlice(2, 255).next shouldBe None
    CompactionSlice(0, 255).next shouldBe Some(CompactionSlice(1, 0))
  }

  behavior of "the settings"

  it should "be inert by default: a window of 0 and a pause, with each key missing" taggedAs UnitTest in {
    HistorySettings.fromConfig(ConfigFactory.empty()) shouldBe HistorySettings.Default
    HistorySettings.Default.transactions shouldBe BigInt(0)
  }

  it should "read history.transactions and history.prune.compaction-pause, and refuse a negative window" taggedAs UnitTest in {
    val read = HistorySettings.fromConfig(
      ConfigFactory.parseString("history { transactions = 2350000, prune { compaction-pause = 750 milliseconds } }")
    )
    read shouldBe HistorySettings(BigInt(2350000), 750.millis)
    an[IllegalArgumentException] should be thrownBy HistorySettings.fromConfig(
      ConfigFactory.parseString("history { transactions = -1 }")
    )
  }

  it should "be what history.conf ships: the window 0 and a pause, under the key the node reads" taggedAs UnitTest in {
    val shipped = com.chipprbots.ethereum.utils.Config.config
    shipped.getInt("history.transactions") shouldBe 0
    HistorySettings.fromConfig(shipped) shouldBe HistorySettings(BigInt(0), 2.seconds)
  }
