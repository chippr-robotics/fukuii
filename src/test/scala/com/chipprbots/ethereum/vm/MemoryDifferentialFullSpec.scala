package com.chipprbots.ethereum.vm

import org.scalatest.funsuite.AnyFunSuite

import com.chipprbots.ethereum.testing.Tags.*

/** Spec 021 S4, GT-2 for memory, the full suite (T083, T097; plan S4 Gate, quickstart §2b): >= 10^6 generated operation
  * sequences (about 3 × 10^7 operations) against the oracle `vm.oracle.ImmutableMemory`, with T089's heap check after
  * every operation. Tagged `DifferentialTest`, so it runs beside the UInt256 and word-stack full suites in their CI
  * step and is excluded from the tiers. Locally: `sbt "testOnly *MemoryDifferentialFullSpec"`. The named rows M01–M15
  * run in MemoryDifferentialSpec, MemoryPathRowsSpec, CallInputViewSpec and TracerPreStepMemorySpec, in every tier. The
  * run's figures are research.md §B row 14.
  *
  * B-938: `FUKUII_MEMDIFF_SHARD=i/n` (0 <= i < n) runs only the i-th of n contiguous slices of the 10^6 sequences, so
  * CI can run the slices as parallel jobs. The n slices together are exactly the unsharded run: same seed, same
  * sequence indices. Unset, the spec runs all of them, as the nightly does.
  */
class MemoryDifferentialFullSpec extends AnyFunSuite:

  private val Seed = 0x46554c4c4d454dL // "FULLMEM"
  private val Sequences = 1_000_000L

  /** The slice `[from, until)` this run covers, from `FUKUII_MEMDIFF_SHARD`. A malformed value fails the run. */
  private def slice(spec: Option[String]): (Long, Long, String) = spec.map(_.trim).filter(_.nonEmpty) match
    case None => (0L, Sequences, "all")
    case Some(v) =>
      v.split('/') match
        case Array(i, n) if i.toIntOption.nonEmpty && n.toIntOption.nonEmpty =>
          val (shard, shards) = (i.toInt, n.toInt)
          require(shards >= 1 && shard >= 0 && shard < shards, s"FUKUII_MEMDIFF_SHARD=$v: need 0 <= i < n")
          (Sequences * shard / shards, Sequences * (shard + 1) / shards, s"shard $shard of $shards")
        case _ => throw new IllegalArgumentException(s"FUKUII_MEMDIFF_SHARD=$v: expected i/n")

  test("memory differential full: >= 10^6 sequences equal the oracle, within the heap bound", DifferentialTest) {
    val (from, until, label) = slice(sys.env.get("FUKUII_MEMDIFF_SHARD"))
    info(f"sequences [$from%,d, $until%,d) of $Sequences%,d ($label)")
    val start = System.nanoTime()
    val result =
      MemoryDifferentialRows.runSequences(Seed, until - from, checkHeap = true, batch = 20_000, from = from)(line =>
        info(line)
      )
    val seconds = (System.nanoTime() - start) / 1e9
    info(
      f"${result.sequences}%,d sequences, ${result.operations}%,d operations, ${result.failures.size} differences, " +
        f"$seconds%.1f s"
    )
    assert(result.failures.isEmpty, result.failures.mkString("\n  ", "\n  ", ""))
    assert(result.sequences == until - from)
  }
