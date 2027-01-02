package com.chipprbots.ethereum.chainspec

import java.io.File
import java.io.PrintStream
import java.nio.file.Paths

import cats.syntax.all.*

import scala.util.Try

import com.monovore.decline.Command
import com.monovore.decline.Opts
import com.typesafe.config.Config as TypesafeConfig
import com.typesafe.config.ConfigFactory
import com.typesafe.config.ConfigValueFactory
import io.circe.Json

import com.chipprbots.ethereum.vm.EvmThreadSettings

/** `fukuii chains list|validate` (spec 024 FR-006, contracts/cli.md): the registry as the node would load it, without a
  * node. Neither opens a datadir, binds a port or starts an actor system. Results go to stdout, so they can be piped;
  * diagnostics to stderr.
  *
  * Exit codes: 0 the registry loads; 1 at least one entry or setting is refused, the JVM's EVM stack size included; 2 a
  * usage error, or a `validate` directory that is not one; 3 the `--datadir` check refused (every entry valid), see
  * [[datadirCheck]].
  */
object ChainsCli:

  val Ok = 0
  val Refused = 1
  val Usage = 2
  val DatadirRefused = 3

  private enum Action:
    case List(json: Boolean, verbose: Boolean)
    case Validate(dir: Option[String], json: Boolean, datadir: Option[String])

  private val jsonOpt = Opts.flag("json", "Print JSON instead of a table.").orFalse

  private val listCommand = Command("list", "List every chain the registry holds, sorted by key.")(
    (jsonOpt, Opts.flag("verbose", "Add the network id, the declared genesis hash and resource profiles.").orFalse)
      .mapN(Action.List.apply)
  )

  private val validateCommand =
    Command("validate", "Validate every entry and report every error, not only the first.")(
      (
        Opts.argument[String]("dir").orNone,
        jsonOpt,
        Opts
          .option[String](
            "datadir",
            "Also open this datadir read-only and check it against the selected chain (fukuii.blockchains.network); " +
              "never writes."
          )
          .orNone
      ).mapN(Action.Validate.apply)
    )

  private val rootCommand = Command("chains", "Inspect and validate the chain registry (spec 024).")(
    Opts.subcommand(listCommand).orElse(Opts.subcommand(validateCommand))
  )

  def main(args: Array[String]): Unit =
    EvmThreadSettings.checkOrExit() // as the node does, before anything else (B-1057)
    sys.exit(run(args.toIndexedSeq, ConfigFactory.load().getConfig("fukuii.blockchains"), System.out, System.err))

  /** The command, with its configuration and streams passed in so a test can capture them. `blockchains` is the
    * `fukuii.blockchains` block the node would read.
    */
  def run(args: Seq[String], blockchains: => TypesafeConfig, out: PrintStream, err: PrintStream): Int =
    rootCommand.parse(args, sys.env) match
      case Left(help) =>
        err.println(help.toString)
        if help.errors.isEmpty then Ok else Usage
      case Right(Action.List(json, verbose)) =>
        val report = ChainRegistry.report(blockchains)
        val kept = report.entries.collect { case e @ ChainRegistry.EntryReport(_, _, Right(_), _) => e }
        if json then out.println(listJson(kept).spaces2) else out.print(listTable(kept, verbose))
        report.warnings.foreach(w => err.println(s"WARN  $w"))
        report.errors.foreach(e => err.println(e.render))
        if report.errors.isEmpty then Ok else Refused
      case Right(Action.Validate(dir, json, datadir)) =>
        dir match
          case Some(d) if !isDirectory(d) =>
            err.println(s"'$d' is not a directory")
            Usage
          case _ =>
            val config = dir match
              case Some(d) => blockchains.withValue(ChainRegistry.CustomChainsDirKey, ConfigValueFactory.fromAnyRef(d))
              case None    => blockchains
            val report = ChainRegistry.report(config)
            // An invalid registry ends it at 1: the chain the datadir would be checked against may be one of the invalid
            // entries, and a datadir verdict from a registry that does not load would mislead. The datadir is not opened.
            val check = datadir.map(d => DatadirCheck.of(d, report, config, ran = report.errors.isEmpty))
            if json then out.println(validateJson(report, check).spaces2)
            else out.print(validateText(report) + check.fold("")(datadirText))
            report.warnings.foreach(w => err.println(s"WARN  $w"))
            if report.errors.nonEmpty then Refused
            else if check.exists(!_.ok) then DatadirRefused
            else Ok

  // ---- the datadir check ---------------------------------------------------------------------------------------------

  /** What `validate --datadir` found: the outcome, one line, and the errors a refusal carries. */
  final private[chainspec] case class DatadirCheck(
      path: String,
      chainKey: Option[String],
      outcome: String,
      ok: Boolean,
      detail: String,
      errors: Seq[(String, String)]
  )

  private[chainspec] object DatadirCheck:

    private def refused(path: String, key: Option[String], outcome: String, name: String, message: String) =
      DatadirCheck(path, key, outcome, ok = false, message, Seq(name -> message))

    /** Runs the check, read-only, for the chain `fukuii.blockchains.network` selects; `ran = false` (the registry is
      * invalid) skips it.
      */
    def of(path: String, report: ChainRegistry.Report, blockchains: TypesafeConfig, ran: Boolean): DatadirCheck =
      val chainKey = Try(blockchains.getString("network")).toOption
      if !ran then DatadirCheck(path, chainKey, "skipped", ok = false, "not checked: the registry has errors", Nil)
      else
        val selected = for
          key <- chainKey.toRight(("NoChainSelected", "fukuii.blockchains.network is not set"))
          spec <- report.entries
            .collectFirst { case ChainRegistry.EntryReport(`key`, _, Right(spec), _) => spec }
            .toRight(("UnknownChainKey", s"'$key' is not a chain in the registry"))
        yield key -> spec
        selected match
          case Left((name, message)) => refused(path, chainKey, "refused", name, message)
          case Right((key, spec)) =>
            DatadirCompatibility.readOnly(Paths.get(path), key, spec.blockchainConfig) match
              case DatadirCompatibility.ReadOnlyResult.NoDatabase(dir) =>
                refused(path, Some(key), "no-database", "DatadirNotFound", s"there is no RocksDB database at $dir")
              case DatadirCompatibility.ReadOnlyResult.Unreadable(message) =>
                refused(path, Some(key), "unreadable", "DatadirUnreadable", message)
              case DatadirCompatibility.ReadOnlyResult.Checked(None, _) =>
                DatadirCheck(
                  path,
                  Some(key),
                  "no-record",
                  ok = true,
                  s"no record yet: the datadir has none, so the next start of '$key' passes and records it",
                  Nil
                )
              case DatadirCompatibility.ReadOnlyResult.Checked(Some(_), Right(None)) =>
                DatadirCheck(path, Some(key), "compatible", ok = true, s"compatible with '$key'", Nil)
              case DatadirCompatibility.ReadOnlyResult.Checked(Some(_), Right(Some(_))) =>
                DatadirCheck(
                  path,
                  Some(key),
                  "will-update",
                  ok = true,
                  s"compatible with '$key': a fork moved ahead of the head, so the record would be updated on the next " +
                    "start (nothing was written)",
                  Nil
                )
              case DatadirCompatibility.ReadOnlyResult.Checked(Some(_), Left(errors)) =>
                DatadirCheck(
                  path,
                  Some(key),
                  "refused",
                  ok = false,
                  s"refused for '$key'",
                  errors.toList.map(e => e.name -> e.message)
                )

  private def datadirText(c: DatadirCheck): String =
    val status = if c.ok then "OK   " else "ERROR"
    s"$status datadir ${c.path}: ${c.detail}\n" + c.errors.map((n, m) => s"      [$n] $m\n").mkString

  private def datadirJson(c: DatadirCheck): Json =
    Json.obj(
      "path" -> Json.fromString(c.path),
      "chainKey" -> c.chainKey.fold(Json.Null)(Json.fromString),
      "outcome" -> Json.fromString(c.outcome),
      "ok" -> Json.fromBoolean(c.ok),
      "errors" -> Json.arr(
        c.errors.map((n, m) => Json.obj("name" -> Json.fromString(n), "message" -> Json.fromString(m)))*
      )
    )

  private def isDirectory(path: String): Boolean = new File(path).isDirectory

  // ---- list ----------------------------------------------------------------------------------------------------------

  private def spec(e: ChainRegistry.EntryReport): ChainSpec = e.result.toOption.get

  private def yesNo(b: Boolean) = if b then "yes" else "no"

  private[chainspec] def listTable(entries: Seq[ChainRegistry.EntryReport], verbose: Boolean): String =
    val header = Seq("CHAIN", "CHAIN-ID", "FAMILY", "CONSENSUS", "FINALITY", "SNAP") ++
      (if verbose then Seq("NETWORK-ID", "GENESIS-HASH") else Nil) :+ "SOURCE"
    val rows = entries.map { e =>
      val s = spec(e)
      Seq(
        s.chainKey,
        s.blockchainConfig.chainId.value.toString,
        s.family.key,
        s.consensus.key,
        s.finalityRule.key,
        yesNo(s.defaultSnapSync)
      ) ++ (if verbose then
              Seq(s.blockchainConfig.networkId.toString, s.declaredGenesisHash.fold("-")(GenesisHash.render))
            else Nil) :+ sourceText(e)
    }
    val widths = header.indices.map(i => (header +: rows).map(_(i).length).max)
    def line(cells: Seq[String]) =
      cells.zip(widths).map((c, w) => c.padTo(w, ' ')).mkString("  ").stripTrailing + "\n"
    val profileLines = (e: ChainRegistry.EntryReport) =>
      if !verbose then ""
      else
        spec(e).resourceProfiles.toSeq
          .sortBy(_._1)
          .map { (role, p) =>
            val fields = Seq(
              p.heapHint.map(b => s"heap-hint=$b"),
              p.engineMemoryBudget.map(b => s"engine-memory-budget=$b"),
              p.retentionWindowBlocks.map(n => s"retention-window-blocks=$n")
            ).flatten
            s"    resources.$role: ${fields.mkString(", ")}\n"
          }
          .mkString
    line(header) + entries.zip(rows).map((e, r) => line(r) + profileLines(e)).mkString

  private def sourceText(e: ChainRegistry.EntryReport): String = e.source match
    case ChainSpecSource.BuiltIn(origin) => origin
    case ChainSpecSource.Managed(path)   => s"managed:$path"
    case ChainSpecSource.Operator(path)  => path.toString

  private[chainspec] def listJson(entries: Seq[ChainRegistry.EntryReport]): Json =
    Json.arr(entries.map { e =>
      val s = spec(e)
      Json.obj(
        "chainKey" -> Json.fromString(s.chainKey),
        "chainId" -> Json.fromString(s.blockchainConfig.chainId.value.toString),
        "networkId" -> Json.fromLong(s.blockchainConfig.networkId),
        "family" -> Json.fromString(s.family.key),
        "consensus" -> Json.fromString(s.consensus.key),
        "finalityRule" -> Json.fromString(s.finalityRule.key),
        "defaultSnapSync" -> Json.fromBoolean(s.defaultSnapSync),
        "genesisHash" -> s.declaredGenesisHash.fold(Json.Null)(h => Json.fromString(GenesisHash.render(h))),
        "source" -> Json.fromString(sourceText(e)),
        "shadowed" -> Json.fromBoolean(e.shadows),
        "resources" -> Json.obj(s.resourceProfiles.toSeq.sortBy(_._1).map { (role, p) =>
          role -> Json.obj(
            Seq(
              p.heapHint.map(b => "heapHint" -> Json.fromLong(b)),
              p.engineMemoryBudget.map(b => "engineMemoryBudget" -> Json.fromLong(b)),
              p.retentionWindowBlocks.map(n => "retentionWindowBlocks" -> Json.fromInt(n))
            ).flatten*
          )
        }*)
      )
    }*)

  // ---- validate ------------------------------------------------------------------------------------------------------

  private[chainspec] def validateText(report: ChainRegistry.Report): String =
    val width = (report.entries.map(_.chainKey.length) :+ 1).max
    val entries = report.entries.map { e =>
      val status = if e.errors.isEmpty then "OK   " else "ERROR"
      s"$status ${e.chainKey.padTo(width, ' ')}  ${sourceText(e)}\n" + e.errors
        .map(x => s"      ${x.render}\n")
        .mkString
    }
    val registry = report.registryErrors.map(x => s"ERROR ${x.render}\n")
    val invalid = report.entries.count(_.errors.nonEmpty)
    val summary =
      if report.errors.isEmpty then s"all ${report.entries.size} entries valid\n"
      else
        s"$invalid of ${report.entries.size} entries invalid" +
          (if report.registryErrors.nonEmpty then s", ${report.registryErrors.size} registry error(s)" else "") + "\n"
    registry.mkString + entries.mkString + summary

  private def errorJson(e: ChainSpecError) =
    Json.obj("name" -> Json.fromString(e.name), "message" -> Json.fromString(e.message))

  private[chainspec] def validateJson(report: ChainRegistry.Report, datadir: Option[DatadirCheck] = None): Json =
    Json
      .obj(
        "entries" -> Json.arr(report.entries.map { e =>
          Json.obj(
            "chainKey" -> Json.fromString(e.chainKey),
            "source" -> Json.fromString(sourceText(e)),
            "ok" -> Json.fromBoolean(e.errors.isEmpty),
            "errors" -> Json.arr(e.errors.map(errorJson)*)
          )
        }*),
        "registryErrors" -> Json.arr(report.registryErrors.map(errorJson)*),
        "ok" -> Json.fromBoolean(report.errors.isEmpty && datadir.forall(_.ok))
      )
      .deepMerge(datadir.fold(Json.obj())(c => Json.obj("datadir" -> datadirJson(c))))
