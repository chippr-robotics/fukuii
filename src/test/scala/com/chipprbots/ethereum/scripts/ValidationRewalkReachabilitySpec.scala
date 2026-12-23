package com.chipprbots.ethereum.scripts

import java.nio.file.Files
import java.nio.file.Path

import scala.jdk.CollectionConverters.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 018 C8a review: SNAP's state validation walk (`spawnAccountValidation`, `StateValidator` over the hash store)
  * and the heal it triggers (`HealingOrchestrator.triggerHealingForMissingNodes`) are unreachable today. Every route
  * into `validateState()` either sets `healingValidatedRoot` to the current root first, which makes it short-circuit
  * (pinned by `StateValidationModuleSpec`, "consume the healing clean signal"), or comes after a walk, which only a
  * call that did not short-circuit starts. C8b deletes them; this test is what says so, and fails as soon as a new
  * route appears.
  */
class ValidationRewalkReachabilitySpec extends AnyFlatSpec with Matchers:

  private val main = Path.of("src/main/scala").toAbsolutePath

  /** Every `(file, line number, line)` under src/main whose code (not comment) matches `pattern`. */
  private def uses(pattern: scala.util.matching.Regex): Seq[(String, Int, String)] =
    Files
      .walk(main)
      .iterator
      .asScala
      .filter(_.toString.endsWith(".scala"))
      .toSeq
      .flatMap { f =>
        Files.readAllLines(f).asScala.zipWithIndex.collect {
          case (line, i)
              if !line.trim.startsWith("*") && !line.trim.startsWith("//") &&
                pattern.findFirstIn(line.replaceAll("//.*", "")).isDefined =>
            (main.relativize(f).toString, i + 1, line)
        }
      }

  private def text(file: String): String = Files.readString(main.resolve(file))

  private val Orchestrator = "com/chipprbots/ethereum/blockchain/sync/snap/controller/HealingOrchestrator.scala"
  private val Validation = "com/chipprbots/ethereum/blockchain/sync/snap/controller/StateValidationModule.scala"

  "validateState()" should "be called only after healingValidatedRoot is set, or from the retry of a walk it started" taggedAs UnitTest in {
    val calls = uses("""\bvalidateState\(\)""".r).filterNot(_._3.contains("def validateState"))
    calls.map(_._1).sorted shouldBe Seq(Orchestrator, Validation)

    val exit = text(Orchestrator)
    val body = exit.substring(exit.indexOf("def completeHealingWalkClean"))
    val set = body.indexOf("healingValidatedRoot = stateRoot")
    val call = body.indexOf("validateState()")
    withClue("the clean exit sets the signal for the current root before it validates: ") {
      set should be >= 0
      set should be < call
    }

    val module = text(Validation)
    val retry = module.substring(module.indexOf("case ValidationRetry(_) =>"))
    withClue("the other call is the retry of a walk, which only a call that did not short-circuit started: ") {
      val arm = retry.substring(0, retry.indexOf("\n  }")) // the arm, to the end of its group
      arm should include("validateState()")
    }
  }

  "triggerHealingForMissingNodes" should "be called only from the validation walk's results" taggedAs UnitTest in {
    uses("""\btriggerHealingForMissingNodes\(""".r)
      .filterNot(_._3.contains("def triggerHealingForMissingNodes"))
      .map(_._1)
      .distinct shouldBe Seq(Validation)
    withClue("and that walk is spawned from validateState's non-short-circuit branch alone: ") {
      uses("""\bspawnAccountValidation\(""".r).filterNot(_._3.contains("def spawnAccountValidation")).map(_._1) shouldBe
        Seq(Validation)
    }
  }
