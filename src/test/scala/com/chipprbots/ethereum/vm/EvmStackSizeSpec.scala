package com.chipprbots.ethereum.vm

import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-1054: the stack of an EVM thread ([[EvmThreads.StackSize]]) is sized from a measurement, and the measurement is
  * kept honest here.
  *
  * [[EvmStackProbe]] runs in a child JVM with `-Xint`, where every frame is an interpreter frame, the largest kind: a
  * compiled frame deoptimised in the middle of a deep execution becomes one. For each kind of frame it finds the least
  * stack that runs 1,025 of them (call depths 0 to 1,024) on one thread. The EVM threads' stack must be at least
  * [[Margin]] times the largest; and 1 MiB, the stack `-Xss1M` gives the launcher's other threads, must not be enough,
  * which is why the EVM does not run on them.
  */
class EvmStackSizeSpec extends AnyFlatSpec with Matchers:

  /** How many times the largest measured stack the EVM threads get. */
  private val Margin = 4L

  private def runProbe(): (Int, String) =
    val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString
    val output = Files.createTempFile("evm-stack-probe", ".log")
    try
      val process = new ProcessBuilder(
        java,
        "-Xint",
        "-Xmx512m",
        "-cp",
        System.getProperty("java.class.path"),
        "com.chipprbots.ethereum.vm.EvmStackProbe"
      ).redirectErrorStream(true).redirectOutput(output.toFile).start()
      val exited = process.waitFor(15, TimeUnit.MINUTES)
      if !exited then process.destroyForcibly()
      val text = Files.readString(output)
      withClue(s"the probe did not exit within 15 minutes:\n$text\n")(exited shouldBe true)
      (process.exitValue, text)
    finally
      Files.deleteIfExists(output)
      ()

  "The EVM threads' stack" should "hold every kind of frame 1,025 deep, interpreted, with a margin; and 1 MiB not" taggedAs (
    UnitTest,
    VMTest
  ) in {
    val (status, output) = runProbe()
    withClue(output) {
      status shouldBe 0
      output should include("DONE")
      val measured: Map[String, (Long, Int)] = output.linesIterator.collect {
        case line if line.startsWith("MIN ") =>
          line.split(' ') match
            case Array(_, kind, bytes, depth) => kind -> (bytes.toLong, depth.toInt)
            case _                            => fail(s"a line the probe does not print: $line")
      }.toMap
      measured.keySet shouldBe DeepCalls.Kind.values.map(_.toString).toSet
      measured.foreach { case (kind, (bytes, depth)) =>
        info(f"$kind: ${bytes / 1024}%,d KiB for call depth $depth")
        withClue(s"$kind: ")(depth shouldBe EvmConfig.MaxCallDepth)
      }
      val largest = measured.values.map(_._1).max
      info(f"largest ${largest / 1024}%,d KiB; the EVM threads have ${EvmThreads.StackSize / 1024}%,d KiB")
      (largest * Margin) should be <= EvmThreads.StackSize
      output should include(s"AT-1M ${DeepCalls.Kind.Call} overflow")
    }
  }
