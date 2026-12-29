package com.chipprbots.ethereum.cli

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

import scala.jdk.CollectionConverters.*

import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.ephemery.EphemeryTestInputs
import com.chipprbots.ethereum.testing.Tags.*

/** What `fukuii cli ephemery-fetch` exits with, through the launcher's own entry (which `main` passes to `sys.exit`).
  */
class CliLauncherSpec extends AnyFlatSpec with Matchers with BeforeAndAfterEach:

  private val clock = Clock.fixed(Instant.parse("2026-11-12T10:00:00Z"), ZoneOffset.UTC)
  private var tmp: Path = scala.compiletime.uninitialized

  override def beforeEach(): Unit = tmp = Files.createTempDirectory("eph-launcher-test")
  override def afterEach(): Unit =
    def delete(p: Path): Unit =
      if Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) then
        Files.list(p).iterator().asScala.toList.foreach(delete)
      Files.delete(p)
    delete(tmp)

  private def run(args: String*): Option[Int] =
    val sink = new PrintStream(new ByteArrayOutputStream, true, "UTF-8")
    CliLauncher.ephemeryFetch(args.toSeq, Map.empty, clock, sink, sink)

  // B-1126: the key commands print their result, and a usage error does not repeat a secret.

  /** The exit code, standard output and standard error of a key command. */
  private def keyCommand(args: String*): (Int, String, String) =
    val out = new ByteArrayOutputStream
    val err = new ByteArrayOutputStream
    val code = CliLauncher.keyCommands(
      args.toSeq,
      Map.empty,
      new PrintStream(out, true, "UTF-8"),
      new PrintStream(err, true, "UTF-8")
    )
    (code, out.toString("UTF-8"), err.toString("UTF-8"))

  private val accountKey = "00b11c32957057651d56cd83085ef3b259319057e0e887bd0fdaee657e6f75d0"
  private val keyAddress = "c28e15ebdcbb0bdcb281d9d5084182c9c66d5d12"

  "CliLauncher's key commands" should "print the result on standard output and nothing else" taggedAs (UnitTest) in {
    val keyFile = Files.writeString(tmp.resolve("account.key"), accountKey + "\n")

    keyCommand("derive-address", "--key-file", keyFile.toString) shouldBe ((0, keyAddress + System.lineSeparator(), ""))
  }

  it should "print a generated key pair as two lines a node key file can hold" taggedAs (UnitTest) in {
    val (code, out, err) = keyCommand("generate-key-pairs")

    code shouldBe 0
    err shouldBe empty
    val lines = out.linesIterator.toList
    lines.head should fullyMatch.regex("[0-9a-f]{64}")
    lines(1) should fullyMatch.regex("[0-9a-f]{128}")
  }

  it should "send the warning about a key on the command line to standard error" taggedAs (UnitTest) in {
    val (code, out, err) = keyCommand("derive-address", accountKey)

    code shouldBe 0
    out shouldBe keyAddress + System.lineSeparator()
    err should include("--key-file")
    (err should not).include(accountKey)
  }

  it should "print --help on standard output and exit 0" taggedAs (UnitTest) in {
    val (code, out, err) = keyCommand("derive-address", "--help")

    code shouldBe 0
    out should include("--key-file")
    err shouldBe empty
  }

  it should "exit 2 for a usage error, on standard error" taggedAs (UnitTest) in {
    val (code, out, err) = keyCommand("derive-address")

    code shouldBe 2
    out shouldBe empty
    err should include("Usage:")
  }

  it should "not repeat a key or a passphrase in a usage error" taggedAs (UnitTest) in {
    val keyFile = Files.writeString(tmp.resolve("account.key"), accountKey)

    // A key after --key-file, and a passphrase with an unquoted space, both reach the parser as an unexpected argument.
    val (code1, _, err1) = keyCommand("derive-address", "--key-file", keyFile.toString, accountKey)
    val (code2, _, err2) =
      keyCommand("encrypt-key", "--key-file", keyFile.toString, "--passphrase", "correct", "horse-battery")

    code1 shouldBe 2
    (err1 should not).include(accountKey)
    err1 should include("Unexpected argument: <not shown")
    code2 shouldBe 2
    (err2 should not).include("horse-battery")
  }

  "CliLauncher" should "exit 0 for a release it writes" taggedAs (UnitTest) in {
    run(
      "ephemery-fetch",
      "--from-dir",
      EphemeryTestInputs.releaseDir(165).toString,
      "--out",
      tmp.resolve("o").toString
    ) shouldBe Some(0)
    Files.isDirectory(tmp.resolve("o/ephemery-165/chains")) shouldBe true
  }

  it should "exit 2 for a usage error" taggedAs (UnitTest) in {
    run("ephemery-fetch", "--release", "x") shouldBe Some(2)
    run("ephemery-fetch", "--bogus") shouldBe Some(2)
  }

  it should "exit 78 for a release that is refused" taggedAs (UnitTest) in {
    val bad = Files.createDirectories(tmp.resolve("bad"))
    List("retention.vars", "deposit_contract_block_hash.txt").foreach(f =>
      Files.copy(EphemeryTestInputs.releaseDir(165).resolve(f), bad.resolve(f))
    )
    Files.write(bad.resolve("genesis.json"), "{}".getBytes(StandardCharsets.UTF_8))
    run("ephemery-fetch", "--from-dir", bad.toString, "--out", tmp.resolve("o").toString) shouldBe Some(78)
    Files.exists(tmp.resolve("o/ephemery-165")) shouldBe false
  }

  it should "leave every other command to the generic parser" taggedAs (UnitTest) in {
    run("generate-private-key") shouldBe None
    run() shouldBe None
  }
