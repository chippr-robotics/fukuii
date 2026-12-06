package com.chipprbots.ethereum.testing

import org.apache.pekko.actor.ActorSystem

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.testing.Tags.*

/** B-618: a capture is open to every thread of the JVM. `EthNodeStatusTimestampForkSpec` asserted that a STATUS
  * exchange logs nothing at INFO, and once in a full run a `Network [60s]` summary, logged by a
  * `NetworkPeerManagerActor` another spec had left running, landed in the window. A capture that names its threads
  * keeps the code under test's lines and drops the rest. Each line here is logged and joined before the capture closes,
  * so what lands in the window is fixed, not timed.
  */
class LogCaptureSpec extends AnyFlatSpec with Matchers:

  private val scope = "com.chipprbots.ethereum.testing.LogCaptureSpec"
  private val summary = "Network [60s]: active=0 (0 snap) in=0 out=0 | logged elsewhere"

  // The periodic summary as it reaches a capture: INFO, under the scope, from a thread that is not the caller's.
  private def summaryFromAnotherThread(): Unit =
    val thread = new Thread(() => LoggerFactory.getLogger(s"$scope.Summary").info(summary))
    thread.start()
    thread.join()

  private def ownLine(): Unit = LoggerFactory.getLogger(s"$scope.Own").debug("own line")

  "LogCapture.capture" should "take another thread's INFO line logged in its window (the B-618 flake)" taggedAs UnitTest in {
    val (_, events) = LogCapture.capture(scope) { ownLine(); summaryFromAnotherThread() }
    LogCapture.atInfoOrAbove(events) shouldBe List(s"INFO $summary")
  }

  "LogCapture.captureFrom(callingThread)" should "keep the calling thread's lines and drop another thread's" taggedAs UnitTest in {
    val (_, events) =
      LogCapture.captureFrom(LogCapture.callingThread, scope) { ownLine(); summaryFromAnotherThread() }
    events.map(_.getFormattedMessage) shouldBe List("own line")
    LogCapture.atInfoOrAbove(events) shouldBe empty
  }

  "LogCapture.captureFrom(callingThreadOr(system))" should "keep the system's actor threads and drop another thread's" taggedAs UnitTest in {
    val system = ActorSystem(s"LogCaptureSpec_${java.util.UUID.randomUUID().toString.replace("-", "")}")
    try
      val (_, events) = LogCapture.captureFrom(LogCapture.callingThreadOr(system.name), scope) {
        ownLine()
        val onDispatcher =
          Future(LoggerFactory.getLogger(s"$scope.Actor").debug("dispatcher line"))(using system.dispatcher)
        Await.result(onDispatcher, 10.seconds)
        summaryFromAnotherThread()
      }
      events.map(_.getFormattedMessage) shouldBe List("own line", "dispatcher line")
    finally Await.result(system.terminate(), 10.seconds)
  }
