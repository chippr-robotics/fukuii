package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.LinkedHashMap

import scala.jdk.CollectionConverters.*

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.UnsynchronizedAppenderBase
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.console.Sanitize

/** One WARN or ERROR line, and how often it came.
  *
  * @param firstAt
  *   the epoch millis of its first occurrence among those counted
  * @param lastAt
  *   the epoch millis of its last, whose text `message` is
  * @param message
  *   one line, cleaned, redacted and cut ([[LogText.clean]]), with the exception's class where there was one
  */
final case class RecentLog(
    firstAt: Long,
    lastAt: Long,
    level: String,
    logger: String,
    message: String,
    count: Long
)

/** The newest WARN and ERROR lines of this process, for `mcp_recent_logs` (B-1279): an appender on the root logger that
  * keeps `capacity` distinct lines of each level in memory.
  *
  * Lines of one logger that differ only in their numbers are one entry with a count, so a line repeated for every peer
  * or block does not push out the rest; and the levels are kept apart, so no flood of warnings pushes out an error.
  *
  * The text is cleaned on the logging thread before it is stored: nothing unredacted is ever kept. That costs a bounded
  * number of steps whatever the text's length, and the lock is held for one map update. It never logs: a line logged
  * here would come back through this appender. An exception in it is caught and noted by logback (`doAppend`).
  */
final class RecentLogs(capacity: Int = RecentLogs.Capacity) extends UnsynchronizedAppenderBase[ILoggingEvent]:
  require(capacity > 0, s"capacity must be positive, was $capacity")
  setName(RecentLogs.Name)

  /** Oldest first, by the last occurrence. Guarded by itself. */
  final private class Kept extends LinkedHashMap[(String, String), RecentLog]:
    override def removeEldestEntry(eldest: java.util.Map.Entry[(String, String), RecentLog]): Boolean =
      size > RecentLogs.this.capacity

  private val warnings = new Kept
  private val errors = new Kept

  override protected def append(event: ILoggingEvent): Unit =
    if event.getLevel.isGreaterOrEqual(Level.WARN) then
      val thrown = Option(event.getThrowableProxy).fold("")(t => s" [${simpleName(t.getClassName)}]")
      val message = LogText.clean(Option(event.getFormattedMessage).getOrElse("")) + thrown
      val isError = event.getLevel.isGreaterOrEqual(Level.ERROR)
      record(
        if isError then errors else warnings,
        RecentLog(
          firstAt = event.getTimeStamp,
          lastAt = event.getTimeStamp,
          level = if isError then "ERROR" else "WARN",
          logger = LogText.clean(Option(event.getLoggerName).getOrElse("")),
          message = message,
          count = 1
        )
      )

  private def simpleName(className: String): String = className.drop(className.lastIndexOf('.') + 1).take(80)

  private def record(kept: Kept, line: RecentLog): Unit =
    val key = (line.logger, LogText.shape(line.message))
    kept.synchronized {
      // taken out and put back, so that it is the newest
      val merged = Option(kept.remove(key)).fold(line)(old => line.copy(firstAt = old.firstAt, count = old.count + 1))
      kept.put(key, merged)
    }: Unit

  /** What is kept, newest first. */
  def lines: Vector[RecentLog] =
    List(warnings, errors)
      .flatMap(kept => kept.synchronized(kept.values.asScala.toVector))
      .sortBy(-_.lastAt)
      .toVector

  /** Started, on the root logger; nothing where the logging backend is not logback. */
  def attach(): Unit =
    LoggerFactory.getILoggerFactory match
      case context: LoggerContext =>
        setContext(context)
        start()
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).addAppender(this)
      case _ => ()

  /** Off the root logger, and stopped. */
  def detach(): Unit =
    LoggerFactory.getILoggerFactory match
      case context: LoggerContext =>
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).detachAppender(this): Unit
        stop()
      case _ => ()

object RecentLogs:
  val Name: String = "MCP-RECENT-LOGS"

  /** The distinct lines kept of each level. */
  val Capacity: Int = 200

  /** This process's, attached by `Fukuii.main`. */
  val Node: RecentLogs = new RecentLogs

  /** The root logger's level now: no line below it is logged, but by a logger given a level of its own. */
  def rootLevel: Option[String] =
    LoggerFactory.getILoggerFactory match
      case context: LoggerContext =>
        Option(context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).getLevel).map(_.toString)
      case _ => None

/** A log message made fit to hand to a model: one line, with what looks like a secret taken out. */
private[mcp] object LogText:

  val MaxChars: Int = 400

  /** How much of a message is read before it is cut to [[MaxChars]]: redaction shortens a line. */
  private val ReadChars: Int = 1000

  private val Redacted = "[redacted]"

  // Every pattern is a run of one class or a bounded one, so none backtracks more than its bound.
  private val UrlCredentials = "://[^\\s/]{1,256}@".r
  private val Jwt = "eyJ[A-Za-z0-9_-]{4,}(?:\\.[A-Za-z0-9_-]+){1,4}".r
  private val AuthScheme = "(?i)\\b(bearer|basic)\\s+[A-Za-z0-9+/=._~-]{6,}".r

  /** What follows may hold spaces, so the rest of the line goes. */
  private val PhraseSecret =
    "(?i)(password|passwd|passphrase|mnemonic|seed[ _-]?phrase)(['\"]?(?:\\s{0,4}[=:]|\\s{1,4}is\\s)).*".r
  private val KeySecret =
    ("(?i)(secret|token|api[ _-]?key|private[ _-]?key|signing[ _-]?key|authorization|credentials?)" +
      "(['\"]?(?:\\s{0,4}[=:]|\\s{1,4}is\\s)\\s{0,4})(?:\"[^\"]*\"|'[^']*'|[^\\s,;&\"']+)").r

  /** A private key and a hash look the same: 32 bytes of hex. Both go. A key with leading zeros dropped is shorter; an
    * address, of 40 digits, stays.
    */
  private val LongHex = "(?:0x)?[0-9a-fA-F]{56,}".r

  private val TrailingToken = "[A-Za-z0-9+/=_.~-]*…$".r

  /** `text` as one line of printable text, at most [[MaxChars]] long, less what is shaped like a private key, a token,
    * a password or a URL's credentials. Escape sequences and control characters go first, so none can split a secret in
    * two and hide it from the patterns.
    */
  def clean(text: String): String =
    val line = Sanitize.line(text, ReadChars)
    // a secret cut in two is no longer shaped like one: the piece at the cut goes. The ellipsis alone does not tell: it
    // also stands for the lines after the first
    val cut = line.length >= ReadChars || text.length >= ReadChars * Sanitize.InputFactor
    val whole = if cut && line.endsWith("…") then TrailingToken.replaceFirstIn(line, "…") else line
    val steps: List[String => String] = List(
      UrlCredentials.replaceAllIn(_, s"://$Redacted@"),
      Jwt.replaceAllIn(_, Redacted),
      AuthScheme.replaceAllIn(_, m => s"${m.group(1)} $Redacted"),
      PhraseSecret
        .replaceAllIn(_, m => scala.util.matching.Regex.quoteReplacement(s"${m.group(1)}${m.group(2)}") + Redacted),
      KeySecret
        .replaceAllIn(_, m => scala.util.matching.Regex.quoteReplacement(s"${m.group(1)}${m.group(2)}") + Redacted),
      LongHex.replaceAllIn(_, m => s"[${m.matched.stripPrefix("0x").length} hex digits redacted]")
    )
    val redacted = steps.foldLeft(whole)((s, step) => step(s))
    if redacted.length > MaxChars then redacted.take(MaxChars) + "..." else redacted

  private val Numbers = "(?:0x)?[0-9][0-9a-fA-F]*".r

  /** The message with its numbers taken out: two lines of one shape are a repeat. */
  def shape(message: String): String = Numbers.replaceAllIn(message, "#")
