package com.chipprbots.ethereum.nodebuilder

import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 023 T068: how long a SIGTERM waits for the requests in flight. */
class StdNodeDrainBoundSpec extends AnyFlatSpec with Matchers:

  "the SIGTERM drain bound" should "be at most half of shutdown-timeout, so that the first of the stop's steps does not take a step's budget" taggedAs
    UnitTest in {
      // the shipped defaults: admin.drain-timeout 30 s, shutdown-timeout 15 s
      StdNode.sigtermDrainBound(30.seconds, 15.seconds) shouldBe 7500.millis
      StdNode.sigtermDrainBound(30.seconds, 60.seconds) shouldBe 30.seconds
    }

  it should "be the drain timeout when that is shorter" taggedAs UnitTest in {
    StdNode.sigtermDrainBound(2.seconds, 15.seconds) shouldBe 2.seconds
  }

  it should "be the drain timeout alone when shutdown-timeout is infinite" taggedAs UnitTest in {
    StdNode.sigtermDrainBound(30.seconds, Duration.Inf) shouldBe 30.seconds
  }

  it should "fit the stop: the drain step's budget stays within shutdown-timeout plus the own-wait margin" taggedAs
    UnitTest in {
      val shutdown = 15.seconds
      val step = StdNode.sigtermDrainBound(30.seconds, shutdown) + StdNode.OwnWaitMargin
      step should be <= (shutdown + StdNode.OwnWaitMargin)
    }
