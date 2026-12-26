package com.chipprbots.ethereum

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** A removed configuration key is warned of where an operator reads it: in the log file, which the node truncates as it
  * starts, and on the console, once each, at the log level the node ships with.
  *
  * Each case runs the real entry point in a child JVM with the shipped `logback.xml`. None starts a node: the first
  * stops at a BLS backend that does not exist, which is checked after the log file is truncated and before anything is
  * opened; the others stop at the configuration, or at the command line.
  */
class StartupWarningsSpec extends AnyFlatSpec with Matchers:

  private val Stale = "a line of the run before"
  private val Warning = "fukuii.node-caching is ignored"

  final private case class Run(status: Int, console: String, logFile: String, datadirEntries: List[String])

  private def runMain(
      mainClass: String,
      settings: List[String],
      args: List[String] = Nil,
      operatorChain: Option[String] = None
  ): Run =
    val root = Files.createTempDirectory("startup-warnings")
    val datadir = root.resolve("data")
    val logs = Files.createDirectory(root.resolve("logs"))
    val logFile = Files.writeString(logs.resolve("fukuii.log"), s"$Stale\n")
    val chains = Files.createDirectory(root.resolve("chains"))
    operatorChain.foreach(text => Files.writeString(chains.resolve("mynet-chain.conf"), text))
    val output = root.resolve("console")
    try
      val command =
        List(
          Paths.get(System.getProperty("java.home"), "bin", "java").toString,
          "-Xmx256m",
          // the JVM check (JvmFlagGuard) refuses JDK 25 without it
          "-XX:+IgnoreUnrecognizedVMOptions",
          "-XX:+UnlockDiagnosticVMOptions",
          "-XX:-ReduceAllocationMerges",
          "-Dlogback.configurationFile=logback.xml",
          s"-Dfukuii.datadir=$datadir",
          s"-Dfukuii.tmpdir=$datadir/tmp",
          s"-Dlogging.logs-dir=$logs",
          s"-Dfukuii.blockchains.custom-chains-dir=$chains",
          "-Dfukuii.node-caching.max-size=1"
        ) ++ settings.map(s => s"-Dfukuii.$s") ++
          ("-cp" :: System.getProperty("java.class.path") :: mainClass :: args)
      val process = new ProcessBuilder(command*).redirectErrorStream(true).redirectOutput(output.toFile).start()
      val exited = process.waitFor(60, TimeUnit.SECONDS)
      if !exited then process.destroyForcibly()
      val console = Files.readString(output)
      withClue(s"$mainClass did not exit within 60 s:\n$console\n")(exited shouldBe true)
      Run(process.exitValue, console, Files.readString(logFile), entries(datadir))
    finally deleteTree(root)

  private def entries(dir: Path): List[String] =
    Option(dir.toFile.list()).fold(Nil)(_.toList)

  private def deleteTree(path: Path): Unit =
    if Files.isDirectory(path) then entries(path).foreach(name => deleteTree(path.resolve(name)))
    val _ = Files.deleteIfExists(path)

  /** What a failure shows: the log lines, without logback's own status and the banner. */
  private def shown(run: Run): String =
    s"exit ${run.status}\nconsole:\n${logLines(run.console)}\nfile:\n${logLines(run.logFile)}\n"
  private def logLines(text: String): String =
    text.linesIterator.filter(l => l.contains(" - ") && !l.contains("|-")).mkString("\n")

  private def count(text: String, part: String): Int = text.sliding(part.length).count(_ == part)

  "A node with a removed key set" should "say so once in its log file, after truncating it, and once on the console" taggedAs
    UnitTest in {
      val run = runMain("com.chipprbots.ethereum.Fukuii", List("vm.bls12-381-backend=no-such-backend"))
      withClue(shown(run)) {
        run.status shouldBe 1
        run.console should include("no-such-backend") // it got past the truncation
        (run.logFile should not).include(Stale)
        count(run.logFile, Warning) shouldBe 1
        count(run.console, Warning) shouldBe 1
      }
    }

  it should "say what the chain registry has to say there too, once" taggedAs UnitTest in {
    // an operator's copy of a built-in chain, which must declare its genesis hash and does not
    val copied = scala.util.Using
      .resource(scala.io.Source.fromResource("conf/base/chains/sepolia-chain.conf"))(_.getLines().toList)
      .filterNot(_.trim.startsWith("genesis-hash"))
      .mkString("\n")
    val notice = "no genesis-hash declared"
    val run =
      runMain("com.chipprbots.ethereum.Fukuii", List("vm.bls12-381-backend=no-such-backend"), Nil, Some(copied))
    withClue(shown(run)) {
      run.status shouldBe 1
      run.console should include("no-such-backend")
      count(run.logFile, notice) shouldBe 1
      count(run.console, notice) shouldBe 1
    }
  }

  it should "say so too when the configuration is refused, with nothing created" taggedAs UnitTest in {
    val run = runMain("com.chipprbots.ethereum.Fukuii", List("state.path-live=false"))
    withClue(shown(run)) {
      run.status shouldBe 1
      run.console should include("fukuii.state.path-live = false")
      count(run.console, Warning) shouldBe 1
      count(run.logFile, Warning) shouldBe 1
      run.datadirEntries shouldBe empty
    }
  }

  "checkpoint" should "say so once" taggedAs UnitTest in {
    val run = runMain("com.chipprbots.ethereum.blockchain.checkpoint.CheckpointCli", Nil, List("--help"))
    withClue(shown(run)) {
      run.status shouldBe 2
      count(run.console, Warning) shouldBe 1
    }
  }
