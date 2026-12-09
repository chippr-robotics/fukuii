package com.chipprbots.ethereum.vm

import org.scalatest.funsuite.AnyFunSuite

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 021 S4, GT-2 for memory, the full suite (T083, T097; plan S4 Gate, quickstart §2b): >= 10^6 generated operation
  * sequences (about 3 × 10^7 operations) against the oracle `vm.oracle.ImmutableMemory`, with T089's heap check after
  * every operation. Tagged `DifferentialTest`, so it runs beside the UInt256 and word-stack full suites in their CI
  * step and is excluded from the tiers. Locally: `sbt "testOnly *MemoryDifferentialFullSpec"`. The named rows M01–M15
  * run in MemoryDifferentialSpec, MemoryPathRowsSpec, CallInputViewSpec and TracerPreStepMemorySpec, in every tier. The
  * run's figures are research.md §B row 14.
  */
class MemoryDifferentialFullSpec extends AnyFunSuite:

  private val Seed = 0x46554c4c4d454dL // "FULLMEM"
  private val Sequences = 1_000_000L

  test("memory differential full: >= 10^6 sequences equal the oracle, within the heap bound", DifferentialTest) {
    val start = System.nanoTime()
    val result =
      MemoryDifferentialRows.runSequences(Seed, Sequences, checkHeap = true, batch = 20_000)(line => info(line))
    val seconds = (System.nanoTime() - start) / 1e9
    info(
      f"${result.sequences}%,d sequences, ${result.operations}%,d operations, ${result.failures.size} differences, " +
        f"$seconds%.1f s"
    )
    assert(result.failures.isEmpty, result.failures.mkString("\n  ", "\n  ", ""))
    assert(result.sequences >= Sequences)
  }
