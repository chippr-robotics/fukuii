package com.chipprbots.ethereum.utils

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-860: the work a fence cannot pause, which the fence names in its `409 busy`. */
class UnpausableWorkSpec extends AnyFlatSpec with Matchers:

  "UnpausableWork" should "name what runs, earliest first, until each start has ended" taggedAs UnitTest in {
    val work = new UnpausableWork
    work.running shouldBe Nil
    work.started(UnpausableWork.RecoveryScan)
    work.started(UnpausableWork.CheckpointImport)
    work.started(UnpausableWork.RecoveryScan)
    work.running shouldBe List(UnpausableWork.RecoveryScan, UnpausableWork.CheckpointImport)
    work.ended(UnpausableWork.RecoveryScan)
    work.running shouldBe List(UnpausableWork.RecoveryScan, UnpausableWork.CheckpointImport)
    work.ended(UnpausableWork.RecoveryScan)
    work.running shouldBe List(UnpausableWork.CheckpointImport)
    work.ended(UnpausableWork.CheckpointImport)
    work.running shouldBe Nil
  }

  it should "ignore an end of work that is not running" taggedAs UnitTest in {
    val work = new UnpausableWork
    work.ended(UnpausableWork.RecoveryScan)
    work.running shouldBe Nil
    work.started(UnpausableWork.RecoveryScan)
    work.ended(UnpausableWork.RecoveryScan)
    work.ended(UnpausableWork.RecoveryScan)
    work.running shouldBe Nil
  }

  it should "mark work running during it, and end it however it ends" taggedAs UnitTest in {
    val work = new UnpausableWork
    work.during(UnpausableWork.CheckpointImport)(work.running) shouldBe List(UnpausableWork.CheckpointImport)
    work.running shouldBe Nil
    an[IllegalStateException] should be thrownBy work.during(UnpausableWork.CheckpointImport)(
      throw new IllegalStateException("boom")
    )
    work.running shouldBe Nil
  }
