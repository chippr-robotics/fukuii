package com.chipprbots.ethereum.vm

import org.scalatest.funsuite.AnyFunSuite

import com.chipprbots.ethereum.domain.UInt256DifferentialRows.runOp
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 021 T066, the full suite (plan S3 Gate, GT-2's "stack-vs-value differential"): each word-stack kernel against
  * its `UInt256` member on >= 10^7 generated cases per operation (WordStackKernelRows). Tagged `DifferentialTest`, so
  * it runs beside UInt256DifferentialFullSpec in its own CI steps and is excluded from the tiers. Locally: `sbt
  * "testOnly *WordStackKernelDifferentialFullSpec"`. Each operation's wall time is reported with `info`.
  */
class WordStackKernelDifferentialFullSpec extends AnyFunSuite:

  private val CasesPerOp: Long = 10_000_000L

  for op <- WordStackKernelRows.ops do
    test(s"stack-vs-value full: ${op.name} equals the UInt256 member on >= 10^7 cases", DifferentialTest) {
      val start = System.nanoTime()
      val result = runOp(op, CasesPerOp)
      val seconds = (System.nanoTime() - start) / 1e9
      info(f"${op.name}: ${result.cases}%,d cases, ${result.failures.size} failures, $seconds%.1f s")
      assert(result.failures.isEmpty, result.failures.mkString("\n  ", "\n  ", ""))
      assert(result.cases >= CasesPerOp, s"${result.cases} cases ran")
    }
