package com.chipprbots.ethereum

import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

import scala.collection.mutable.ListBuffer

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.vm.NativeBackends.Backend
import com.chipprbots.ethereum.vm.NativeBackends.NativeBackendUnavailable

/** B-135 follow-up: a precompile backend found missing at call time halts the node, on every thread and executor.
  *
  * The decision cases run [[FatalErrors.decide]] and [[FatalErrors.handle]] as plain functions. The process cases start
  * a child JVM ([[com.chipprbots.ethereum.vm.NativeBackendFatalProbe]]) that raises the error inside `IO` on
  * `IORuntime.global`, as block import does, and check how that JVM ends: Cats Effect's fatal-error handling has to be
  * observed, and a fatal error there would shut down the runtimes this test JVM shares with every other suite.
  */
class FatalErrorsSpec extends AnyFlatSpec with Matchers:

  private def unavailable(cause: Option[Throwable] = None) =
    NativeBackendUnavailable(
      Backend.Bls12381,
      "the native library did not load (LibEthPairings.ENABLED is false)",
      cause
    )

  // ── The decision ───────────────────────────────────────────────────────────────────────────────────────────────────

  "An error with a NativeBackendUnavailable in its cause chain" should "halt, naming the library and the thread" taggedAs (
    UnitTest
  ) in {
    val direct = FatalErrors.decide("io-compute-3", unavailable(Some(new UnsatisfiedLinkError("eth_pairings"))))
    direct shouldBe a[FatalErrors.Action.Halt]
    val message = direct.asInstanceOf[FatalErrors.Action.Halt].message
    message should include("bls12-381")
    message should include("io-compute-3")
    message should include("LibEthPairings.ENABLED is false")
    message should include("eth_pairings")

    val wrapped = new ExecutionException(new RuntimeException("import failed", unavailable()))
    FatalErrors.decide("pekko-dispatcher-7", wrapped) shouldBe a[FatalErrors.Action.Halt]
  }

  "Another VirtualMachineError" should "be logged and reported, not halt" taggedAs UnitTest in {
    FatalErrors.decide("main", new OutOfMemoryError("Java heap space")) shouldBe a[FatalErrors.Action.Report]
  }

  "Any error that ends a thread after Cats Effect shut its runtimes down" should "halt, naming the thread (B-1054)" taggedAs (
    UnitTest
  ) in {
    // what the thread died of may be the fatal error, or what a callback threw while the runtimes shut down
    val rejected = new java.util.concurrent.RejectedExecutionException("Task rejected from a terminated pool")
    for error <- Seq(new StackOverflowError(), rejected, new IllegalStateException("boom")) do
      val decided = FatalErrors.decide("io-compute-5", error, runtimesStopped = true)
      decided shouldBe a[FatalErrors.Action.Halt]
      val message = decided.asInstanceOf[FatalErrors.Action.Halt].message
      message should include("io-compute-5")
      message should include("Cats Effect")
      message should include("Halting")
    // and nothing changes while they run
    FatalErrors.decide("io-compute-5", rejected, runtimesStopped = false) shouldBe FatalErrors.Action.Default
    val running = FatalErrors.decide("io-compute-5", new StackOverflowError(), runtimesStopped = false)
    running shouldBe a[FatalErrors.Action.Report]

    val halts = ListBuffer.empty[Int]
    FatalErrors.handle(Thread.currentThread(), rejected, halts += _, (_, _) => (), runtimesStopped = true)
    halts.toList shouldBe List(1)
  }

  "Any other error" should "be reported as the JVM reports it" taggedAs UnitTest in {
    FatalErrors.decide("main", new IllegalStateException("boom")) shouldBe FatalErrors.Action.Default
  }

  "A cause chain with a cycle" should "end the search" taggedAs UnitTest in {
    val first = new RuntimeException("first")
    val second = new RuntimeException("second", first)
    first.initCause(second)
    FatalErrors.decide("main", first) shouldBe FatalErrors.Action.Default
  }

  "Handling an error" should "halt with status 1 only for a missing backend" taggedAs UnitTest in {
    val halts = ListBuffer.empty[Int]
    val reports = ListBuffer.empty[Throwable]
    def handle(error: Throwable): Unit =
      FatalErrors.handle(Thread.currentThread(), error, halts += _, (_, e) => reports += e)

    handle(unavailable())
    halts.toList shouldBe List(1)
    reports shouldBe empty

    val oom = new OutOfMemoryError("Java heap space")
    val other = new IllegalStateException("boom")
    handle(oom)
    handle(other)
    halts.toList shouldBe List(1)
    reports.toList shouldBe List(oom, other)
  }

  "A halt" should "run the before-halt hook (the TUI restore) before it halts, and only a halt runs it" taggedAs (
    UnitTest
  ) in {
    val events = ListBuffer.empty[String]
    FatalErrors.beforeHalt(() => events.synchronized(events += "restore"))
    try
      FatalErrors.handle(
        Thread.currentThread(),
        new IllegalStateException("boom"),
        _ => events.synchronized(events += "halt"),
        (_, _) => ()
      )
      events.synchronized(events.toList) shouldBe empty
      FatalErrors.handle(
        Thread.currentThread(),
        unavailable(),
        code => events.synchronized(events += s"halt $code"),
        (_, _) => ()
      )
      events.synchronized(events.toList) shouldBe List("restore", "halt 1")
    finally FatalErrors.beforeHalt(() => ())
  }

  it should "halt even when the before-halt hook throws or never returns" taggedAs UnitTest in {
    val halts = ListBuffer.empty[Int]
    val release = new java.util.concurrent.CountDownLatch(1)
    try
      FatalErrors.beforeHalt(() => throw new IllegalStateException("terminal gone"))
      FatalErrors.handle(Thread.currentThread(), unavailable(), halts += _, (_, _) => ())
      halts.toList shouldBe List(1)

      // A hook that blocks: the wait is bounded, and the halt goes ahead.
      FatalErrors.beforeHalt(() => release.await())
      val started = System.nanoTime()
      FatalErrors.runBeforeHalt(scala.concurrent.duration.Duration(50, TimeUnit.MILLISECONDS))
      TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) should be < 5L
      halts.clear()
      FatalErrors.handle(Thread.currentThread(), unavailable(), halts += _, (_, _) => ())
      halts.toList shouldBe List(1)

      // An interrupt on the halting thread neither skips the halt nor escapes it (beacon W1); the flag is kept.
      Thread.currentThread().interrupt()
      halts.clear()
      FatalErrors.handle(Thread.currentThread(), unavailable(), halts += _, (_, _) => ())
      halts.toList shouldBe List(1)
      Thread.interrupted() shouldBe true
    finally
      release.countDown()
      FatalErrors.beforeHalt(() => ())
  }

  // ── In a child JVM, on the Cats Effect runtime block import uses ──────────────────────────────────────────────────

  private def runProbe(hooks: String, run: String): (Int, String) =
    val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString
    val output = Files.createTempFile("native-backend-fatal-probe", ".log")
    try
      val process = new ProcessBuilder(
        java,
        "-Xmx256m",
        "-cp",
        System.getProperty("java.class.path"),
        "com.chipprbots.ethereum.vm.NativeBackendFatalProbe",
        hooks,
        run
      ).redirectErrorStream(true).redirectOutput(output.toFile).start()
      val exited = process.waitFor(60, TimeUnit.SECONDS)
      if !exited then process.destroyForcibly()
      val text = Files.readString(output)
      withClue(s"probe $hooks/$run did not exit within 60 s:\n$text\n")(exited shouldBe true)
      (process.exitValue, text)
    finally
      Files.deleteIfExists(output)
      ()

  "A missing backend raised inside IO, with fukuii's hooks" should "halt the JVM with status 1 (block import)" taggedAs (
    UnitTest
  ) in {
    val (status, output) = runProbe("fukuii", "forget")
    withClue(output) {
      status shouldBe 1
      output should include("bls12-381")
      output should include("Halting")
      (output should not).include("STILL-ALIVE")
    }
  }

  it should "halt the JVM with status 1 (JSON-RPC and Engine API futures)" taggedAs UnitTest in {
    val (status, output) = runProbe("fukuii", "future")
    withClue(output) {
      status shouldBe 1
      output should include("Halting")
      (output should not).include("STILL-ALIVE")
    }
  }

  // Why the hook halts where the error is raised. These pin Cats Effect behaviour the design relies on (3.7.0 on this
  // classpath). If an upgrade changes them, the hook is still correct; re-check whether it is still needed.
  "A missing backend raised inside IO, without the call-time hook" should "leave the JVM running" taggedAs UnitTest in {
    val (status, output) = runProbe("none", "forget")
    withClue(output) {
      status shouldBe 0
      output should include("STILL-ALIVE")
      output should include("NativeBackendUnavailable")
    }
  }

  it should "not reach the JVM default uncaught-exception handler, whose halt never runs" taggedAs UnitTest in {
    val (status, output) = runProbe("uncaught-handler", "forget")
    withClue(output) {
      status shouldBe 0
      output should include("STILL-ALIVE")
      (output should not).include("Halting")
    }
  }

  // ── B-1054: a fatal error in a fiber, in a child JVM ────────────────────────────────────────────────────────────────

  private def runRuntimeProbe(hooks: String, where: String): (Int, String) =
    runProbe(Nil, "com.chipprbots.ethereum.RuntimeFatalProbe", List(hooks, where))

  /** Runs `mainClass` in a child JVM on this classpath: its exit status and its output, stdout and stderr. */
  private def runProbe(jvmArgs: List[String], mainClass: String, args: List[String]): (Int, String) =
    val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString
    val output = Files.createTempFile("runtime-fatal-probe", ".log")
    try
      val classPath = System.getProperty("java.class.path")
      val command = (java :: "-Xmx256m" :: jvmArgs) ++ ("-cp" :: classPath :: mainClass :: args)
      val process = new ProcessBuilder(command*).redirectErrorStream(true).redirectOutput(output.toFile).start()
      val exited = process.waitFor(60, TimeUnit.SECONDS)
      if !exited then process.destroyForcibly()
      val text = Files.readString(output)
      withClue(s"probe $mainClass ${args.mkString(" ")} did not exit within 60 s:\n$text\n")(exited shouldBe true)
      (process.exitValue, text)
    finally
      Files.deleteIfExists(output)
      ()

  // ── B-1054: what both mains run first ───────────────────────────────────────────────────────────────────────────────

  "startRefusals" should "let a process start with the runtime installed and a usable EVM stack size" taggedAs (
    UnitTest
  ) in {
    FatalErrors.startRefusals(runtimeInstalled = true, Right(16L * 1024 * 1024)) shouldBe empty
  }

  it should "refuse a process whose global runtime was in use before it, or whose EVM stack size is unusable" taggedAs (
    UnitTest
  ) in {
    val notInstalled = FatalErrors.startRefusals(runtimeInstalled = false, Right(16L * 1024 * 1024))
    notInstalled should have size 1
    notInstalled.head should include("IORuntime.global was in use")
    notInstalled.head should include("Refusing to start")

    val both = FatalErrors.startRefusals(runtimeInstalled = false, Left("-Dfukuii.evm.thread-stack-size is 'x'"))
    both should have size 2
    both(1) should include("-Dfukuii.evm.thread-stack-size is 'x'")
    both(1) should include("Refusing to start")
  }

  "prepareProcess, after App and Fukuii are initialised" should "install the global runtime and let it start" taggedAs (
    UnitTest
  ) in {
    val (status, output) = runProbe(Nil, "com.chipprbots.ethereum.StartupProbe", Nil)
    withClue(output) {
      status shouldBe 0
      output should include("INSTALLED Some(true)")
      output should include("SECOND true")
      output should include("READY")
      (output should not).include("EXIT")
    }
  }

  it should "refuse to start, status 1, with an EVM stack size that is not a number" taggedAs UnitTest in {
    val (status, output) =
      runProbe(List("-Dfukuii.evm.thread-stack-size=sixteen"), "com.chipprbots.ethereum.StartupProbe", Nil)
    withClue(output) {
      status shouldBe 1
      output should include("EXIT 1")
      output should include("-Dfukuii.evm.thread-stack-size is 'sixteen'")
      output should include("Refusing to start")
      (output should not).include("READY")
    }
  }

  it should "refuse to start, status 1, with an EVM stack size below the least" taggedAs UnitTest in {
    val (status, output) =
      runProbe(List("-Dfukuii.evm.thread-stack-size=1048576"), "com.chipprbots.ethereum.StartupProbe", Nil)
    withClue(output) {
      status shouldBe 1
      output should include("EXIT 1")
      output should include("1048576 bytes: it must be at least")
      (output should not).include("READY")
    }
  }

  // B-1057: the mains that do not run prepareProcess. None gets arguments: none reaches what it would do (a download, a
  // port, a datadir), because the check is the first thing each does.
  it should "be refused at once, status 1, by every other main of fukuii's" taggedAs UnitTest in {
    val mains = List(
      "BootstrapDownload",
      "KeyTool",
      "faucet.Faucet",
      "cli.CliLauncher",
      "blockchain.checkpoint.CheckpointCli",
      "chainspec.ChainsCli",
      "crypto.SignatureValidator",
      "crypto.EcKeyGen"
    )
    for main <- mains do
      val (status, output) =
        runProbe(List("-Dfukuii.evm.thread-stack-size=8388608"), s"com.chipprbots.ethereum.$main", Nil)
      withClue(s"$main:\n$output") {
        status shouldBe 1
        output should include("is 8388608 bytes: it must be at least 12582912 (12 MiB, raised from 8 MiB)")
        output should include("Refusing to start")
        // nothing else was done: no usage, no key, no exception, no log line
        output.linesIterator.filterNot(_.startsWith("WARNING:")).toList should have size 1
      }
  }

  it should "let a main run with a value it can use" taggedAs UnitTest in {
    val (status, output) =
      runProbe(
        List("-Dfukuii.evm.thread-stack-size=12582912"),
        "com.chipprbots.ethereum.cli.CliLauncher",
        List("--help")
      )
    withClue(output) {
      status shouldBe 0
      (output should not).include("Refusing to start")
    }
  }

  // Why: a main added later must run one check or the other, or it fails late on a bad value.
  it should "be checked by every main there is" taggedAs UnitTest in {
    import scala.jdk.CollectionConverters.*
    val sources = Files.walk(Paths.get("src/main/scala")).iterator.asScala.filter(_.toString.endsWith(".scala")).toList
    // the JVM's entry points, not a `main` with other parameters that one of them calls
    val entryPoint = "def main\\(args: Array\\[String\\]\\): Unit|extends App\\b".r
    val mains = sources.map(p => p -> Files.readString(p)).filter((_, text) => entryPoint.findFirstIn(text).isDefined)
    mains should have size 10
    mains.collect {
      case (path, text)
          if !text.contains("FatalErrors.prepareProcess()") && !text.contains("EvmThreadSettings.checkOrExit()") =>
        path.toString
    } shouldBe empty
  }

  "A StackOverflowError inside IO, with fukuii's hooks" should "halt the JVM with status 1 (the compute pool)" taggedAs (
    UnitTest
  ) in {
    val (status, output) = runRuntimeProbe("fukuii", "compute")
    withClue(output) {
      output should include("INSTALLED true")
      status shouldBe 1
      output should include("Cats Effect shut its runtimes down")
      output should include("Halting")
      (output should not).include("STILL-ALIVE")
    }
  }

  it should "halt the JVM with status 1 (the EVM threads)" taggedAs UnitTest in {
    val (status, output) = runRuntimeProbe("fukuii", "evm")
    withClue(output) {
      output should include("INSTALLED true")
      status shouldBe 1
      output should include("fukuii-evm-")
      output should include("Halting")
      (output should not).include("STILL-ALIVE")
    }
  }

  it should "halt the JVM with status 1 (a call on the Engine API's runtime, B-1057)" taggedAs UnitTest in {
    val (status, output) = runRuntimeProbe("fukuii", "engine")
    withClue(output) {
      status shouldBe 1
      output should include("fukuii-evm-")
      output should include("Halting")
      (output should not).include("STILL-ALIVE")
    }
  }

  // What EvmThreads.blocking does not do (it fails its call): import has no caller to tell.
  "A thread the system refuses block import" should "halt the JVM with status 1 (B-1057)" taggedAs UnitTest in {
    val (status, output) = runRuntimeProbe("fukuii", "import-refused")
    withClue(output) {
      status shouldBe 1
      output should include("unable to create native thread")
      output should include("Halting")
      (output should not).include("STILL-ALIVE")
      (output should not).include("RAN")
    }
  }

  // Why: this pins the Cats Effect behaviour of the 12-19 hang. If an upgrade changes it, the hooks are still correct.
  "A StackOverflowError inside IO, without the hooks" should "leave the JVM running with its runtimes shut down" taggedAs (
    UnitTest
  ) in {
    val (status, output) = runRuntimeProbe("none", "compute")
    withClue(output) {
      status shouldBe 0
      output should include("STILL-ALIVE")
      output should include("StackOverflowError")
    }
  }
