package com.chipprbots.ethereum.blockchain.sync

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.UnpausableWork

/** B-860: a counted write that a fence cannot pause is marked by name from its start until it has returned or thrown.
  */
class OffActorWritesUnpausableSpec extends AnyFlatSpec with Matchers:

  given ExecutionContext = ExecutionContext.global

  "OffActorWrites.runUnpausable" should "mark the write from its start until it returns, and count it" taggedAs
    UnitTest in {
      val work = new UnpausableWork
      val writes = new OffActorWrites(work)
      val release = new CountDownLatch(1)
      val written = writes.runUnpausable(UnpausableWork.PathPublish)(release.await(10, TimeUnit.SECONDS))
      work.running shouldBe List(UnpausableWork.PathPublish)
      writes.inFlight shouldBe 1
      release.countDown()
      Await.result(written, 10.seconds) shouldBe true
      Await.result(writes.drained(), 10.seconds)
      // the mark ends on the future's completion callback, which may run just after `Await` returns
      org.scalatest.concurrent.Eventually.eventually(work.running shouldBe Nil)
    }

  it should "end the mark when the write throws" taggedAs UnitTest in {
    val work = new UnpausableWork
    val writes = new OffActorWrites(work)
    val written = writes.runUnpausable(UnpausableWork.PathPublish)(throw new IllegalStateException("boom"))
    Await.ready(written, 10.seconds)
    written.value.get.isFailure shouldBe true
    org.scalatest.concurrent.Eventually.eventually(work.running shouldBe Nil)
  }

  it should "end the mark when the executor refuses the write" taggedAs UnitTest in {
    val work = new UnpausableWork
    val writes = new OffActorWrites(work)
    val refusing = new ExecutionContext:
      def execute(r: Runnable): Unit = throw new java.util.concurrent.RejectedExecutionException("shut down")
      def reportFailure(t: Throwable): Unit = ()
    val written = writes.runUnpausable(UnpausableWork.PathPublish)(1)(using refusing)
    written.value.get.isFailure shouldBe true
    work.running shouldBe Nil
    writes.inFlight shouldBe 0
  }
