package com.chipprbots.ethereum.blockchain.data

import org.apache.pekko.util.ByteString

import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.Seconds
import org.scalatest.time.Span

import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.db.dataSource.EphemDataSource
import com.chipprbots.ethereum.db.storage.BadEntryDelete
import com.chipprbots.ethereum.db.storage.EvmCodeStorage
import com.chipprbots.ethereum.db.storage.StateCommitLock
import com.chipprbots.ethereum.domain.CanonicalHeadLock
import com.chipprbots.ethereum.testing.Tags.UnitTest
import com.chipprbots.ethereum.vm.EvmThreads

/** The state's commit lock and the three that use it: the delete of bad code, which holds it, and the head's lock and
  * the import, which ask whether the calling thread does. Seen from inside a delete.
  */
class StateCommitLockSpec extends AnyFlatSpec with Matchers with Eventually:

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = Span(30, Seconds))

  /** `look` run where a delete of bad code asks whether the head still needs it. */
  private def insideADelete(look: => Boolean): BadEntryDelete =
    val codes = new EvmCodeStorage(EphemDataSource())
    val hash = ByteString(kec256(Array[Byte](1)))
    codes.put(hash, ByteString(2)).commit()
    codes.deleteBadCode(hash, () => look)

  "A delete of bad code" should "hold the state's commit lock while it looks, and let it go" taggedAs UnitTest in {
    var held = false
    insideADelete { held = StateCommitLock.heldByCurrentThread; true } shouldBe BadEntryDelete.Deleted
    held shouldBe true
    StateCommitLock.heldByCurrentThread shouldBe false
  }

  it should "keep a delete of another store waiting until it has ended" taggedAs UnitTest in {
    @volatile var secondLooked = false
    val second = new Thread(() => insideADelete { secondLooked = true; true }: Unit)
    insideADelete {
      second.start()
      eventually(second.getState shouldBe Thread.State.BLOCKED)
      secondLooked shouldBe false
      true
    }: Unit
    second.join(30_000)
    secondLooked shouldBe true
  }

  "The head's lock" should "not be asked for inside it (B-511)" taggedAs UnitTest in {
    val thrown = intercept[IllegalStateException](insideADelete(CanonicalHeadLock.held("a writer")(true)))
    thrown.getMessage should include("a writer asks for the head's lock while it holds the state's commit lock")
    CanonicalHeadLock.held("a writer")(insideADelete(true)) shouldBe BadEntryDelete.Deleted
  }

  "An import" should "stay on the thread of a caller that holds it (B-1092)" taggedAs UnitTest in {
    var inside = Option.empty[Thread]
    insideADelete { inside = Some(ChainImporter.onEvmThread(Thread.currentThread)); true }: Unit
    inside shouldBe Some(Thread.currentThread)
    ChainImporter.onEvmThread(EvmThreads.onEvmThread) shouldBe true
  }
