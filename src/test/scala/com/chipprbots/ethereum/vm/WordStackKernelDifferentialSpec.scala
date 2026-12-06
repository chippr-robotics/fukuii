package com.chipprbots.ethereum.vm

import org.scalatest.funsuite.AnyFunSuite

import com.chipprbots.ethereum.domain.UInt256DifferentialRows.runOp
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 021 T066, the fast suite: each word-stack kernel against its `UInt256` member (WordStackKernelRows) on 2·10^4
  * generated cases, in every tier. The full suite, WordStackKernelDifferentialFullSpec, runs >= 10^7 per operation.
  */
class WordStackKernelDifferentialSpec extends AnyFunSuite:

  private val CasesPerOp: Long = 20_000L

  for op <- WordStackKernelRows.ops do
    test(s"stack-vs-value: ${op.name} equals the UInt256 member", UnitTest, VMTest) {
      val result = runOp(op, CasesPerOp)
      assert(result.failures.isEmpty, result.failures.mkString("\n  ", "\n  ", ""))
      assert(result.cases >= CasesPerOp)
    }

  test("stack-vs-value: every arithmetic opcode's kernel is covered", UnitTest, VMTest) {
    val names = WordStackKernelRows.ops.map(_.name).toSet
    for (op, kernel) <- WordStackKernelRows.opcodeKernels do assert(names.contains(s"in-place $kernel"), s"$op")
    assert(WordStackKernelRows.opcodeKernels.size == 26)
  }
