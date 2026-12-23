package com.chipprbots.ethereum.cli

import java.time.Clock

import scala.collection.immutable.ArraySeq

import com.chipprbots.ethereum.ephemery.EphemeryFetchCli

//scalastyle:off
object CliLauncher:

  def main(args: Array[String]): Unit =
    val arguments: Seq[String] = ArraySeq.unsafeWrapArray(args)
    // The only `cli` command with exit codes (spec 028): a refusal exits 78, a failure to write 1, a usage error 2.
    ephemeryFetch(arguments, sys.env, Clock.systemUTC(), System.out, System.err)
      .orElse(stateFaultInject(arguments, Clock.systemUTC(), System.out, System.err))
      .orElse(
        Option.when(arguments.headOption.contains(BlockReadBenchCli.CommandName))(
          BlockReadBenchCli.main(arguments.tail, System.out, System.err)
        )
      ) match
      case Some(code) => sys.exit(code)
      case None =>
        val code = keyCommands(arguments, sys.env, System.out, System.err)
        if code != 0 then sys.exit(code)

  /** Runs one of the key and genesis commands (`CliCommands.api`); its exit code.
    *
    * The result goes to `stdout` as it is, not through the logger (B-1126). The logger printed nothing at the default
    * level (`logging.logs-level` is ERROR and the result was an INFO line), so `generate-key-pairs > node.key` wrote an
    * empty file; at INFO it printed the result behind a timestamp, and a result can be a private key, which has no
    * place in a log. `--help` goes to `stdout` and is 0; a usage error goes to `stderr` and is 2.
    */
  private[ethereum] def keyCommands(
      arguments: Seq[String],
      env: Map[String, String],
      stdout: java.io.PrintStream,
      stderr: java.io.PrintStream
  ): Int =
    // The warnings about a secret on the command line are written to Console.err.
    Console.withErr(stderr)(CliCommands.api.parse(arguments, env)) match
      case Right(result) =>
        stdout.println(result)
        0
      case Left(help) if help.errors.isEmpty =>
        stdout.println(help.toString)
        0
      case Left(help) =>
        // The rendered text is rewritten: Help has no way to replace its errors (`withErrors` adds to them).
        stderr.println(help.toString.linesIterator.map(withoutSecrets).mkString(System.lineSeparator()))
        2

  private val UnexpectedArgument = "Unexpected argument: "
  private val LongHex = "[0-9a-fA-F]{32,}".r

  /** A line of a usage error without the argument it complains about. The parser quotes the argument it could not
    * place, and for these commands that argument is often the private key (`--key-file k.txt <key>`) or a word of the
    * passphrase (`--passphrase two words`); standard error ends up in a terminal's scrollback, in journals and in CI
    * logs.
    */
  private[cli] def withoutSecrets(line: String): String =
    val shown =
      if line.startsWith(UnexpectedArgument) then
        s"$UnexpectedArgument<not shown: it may be a secret> (a value that contains a space needs quotes)"
      else line
    LongHex.replaceAllIn(shown, "<hex not shown>")

  /** Runs `ephemery-fetch` when it is the command; its exit code, or `None` for any other command. */
  private[ethereum] def ephemeryFetch(
      arguments: Seq[String],
      env: Map[String, String],
      clock: Clock,
      stdout: java.io.PrintStream,
      stderr: java.io.PrintStream
  ): Option[Int] =
    Option.when(arguments.headOption.contains(EphemeryFetchCli.CommandName))(
      EphemeryFetchCli.main(arguments.tail, env, clock, CliCommands.producedBy, stdout, stderr)
    )

  /** Runs `state-fault-inject` (spec 018 T257, B-600) when it is the command; its exit code, or `None` for any other.
    */
  private[ethereum] def stateFaultInject(
      arguments: Seq[String],
      clock: Clock,
      stdout: java.io.PrintStream,
      stderr: java.io.PrintStream
  ): Option[Int] =
    Option.when(arguments.headOption.contains(StateFaultInjectCli.CommandName))(
      StateFaultInjectCli.main(arguments.tail, clock, stdout, stderr)
    )
