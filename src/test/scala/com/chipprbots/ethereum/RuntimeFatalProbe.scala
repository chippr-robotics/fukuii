package com.chipprbots.ethereum

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import com.chipprbots.ethereum.vm.EvmThreads
import com.chipprbots.ethereum.vm.RefusedThreads

/** The child-JVM side of FatalErrorsSpec's B-1054 cases. It raises a `StackOverflowError` inside `IO`, as the EVM
  * raised one on ETC mainnet block 1,431,916, and prints `STILL-ALIVE` and exits 0 if the JVM is still up five seconds
  * later.
  *
  * Arguments:
  *   - the hooks: `none`, or `fukuii` (`FatalErrors.installGlobalRuntime` then `installUncaughtHandler`, as `App.main`
  *     and `Fukuii.start` do);
  *   - where the fiber runs: `compute` (the global runtime's compute pool, where block import ran) or `evm` (shifted
  *     onto the EVM threads, where it runs now), `engine` (`EvmThreads.blocking` on a runtime as the Engine API's), or
  *     `import-refused` (shifted as import is, while the system gives the EVM no thread).
  */
object RuntimeFatalProbe:

  def main(args: Array[String]): Unit =
    val hooks = args(0)
    val where = args(1)
    if hooks == "fukuii" then
      println(s"INSTALLED ${FatalErrors.installGlobalRuntime()}")
      FatalErrors.installUncaughtHandler()

    val overflow = IO.delay[Unit](throw new StackOverflowError("a probe's overflow"))
    def start(execution: IO[Unit], runtime: IORuntime): Unit =
      // As BlockImporter.importWith: the recovery handles NonFatal errors only, so it never sees this one.
      execution.handleError(_ => ()).unsafeRunAndForget()(using runtime)
    where match
      case "evm" => start(overflow.evalOn(EvmThreads.executionContext), IORuntime.global)
      case "engine" =>
        RefusedThreads.onEngineRuntime { runtime =>
          start(EvmThreads.blocking(throw new StackOverflowError("a probe's overflow")), runtime)
          waitToBeHalted()
        }
      case "import-refused" =>
        RefusedThreads.during {
          start(IO.delay(println("RAN")).evalOn(EvmThreads.executionContext), IORuntime.global)
          waitToBeHalted()
        }
      case _ => start(overflow, IORuntime.global)
    waitToBeHalted()
    println("STILL-ALIVE")
    System.out.flush()
    sys.exit(0)

  private def waitToBeHalted(): Unit =
    // Not a test synchronisation: the parent asserts on how this process ends, and a halt happens well within this.
    val _ = new CountDownLatch(1).await(5, TimeUnit.SECONDS)
