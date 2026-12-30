package com.chipprbots.ethereum.jsonrpc.mcp

import java.util.LinkedHashMap

import scala.jdk.CollectionConverters.*
import scala.util.matching.Regex

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.UnsynchronizedAppenderBase
import com.typesafe.config.Config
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

  @volatile private var startedAt: Long = 0

  /** Since when lines are kept: this appender's start, in epoch millis. */
  def since: Long = startedAt

  override def start(): Unit =
    startedAt = System.currentTimeMillis()
    super.start()

  /** The distinct lines whose last occurrence was within the last hour. */
  def lastHour: NodeVerdict.LogLines =
    val from = System.currentTimeMillis() - 3600000L
    val (errors, warnings) = lines.filter(_.lastAt >= from).partition(_.level == "ERROR")
    val cannotFollow = errors.count(e => RecentLogs.cannotFollow(e.message))
    NodeVerdict.LogLines(errors.size, warnings.size, RecentLogs.quietLevel, cannotFollow)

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

  /** [[attach]], on a node whose configuration (the `fukuii` section) serves `mcp` to somebody; else nothing is kept.
    */
  def attachIfServed(config: Config): Unit = if McpServing.of(config).any then attach()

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

  /** Whether `message` says that this node cannot follow its chain with the state it has, or that it waits for its
    * operator for that (`EscalationWatch`, `ArchiveHolds`): a condition that began then and may have ended since. The
    * other lines under these tags are of something that failed.
    */
  def cannotFollow(message: String): Boolean =
    message.startsWith("[STATE-HOLD] This archive ") ||
      message.startsWith("[STATE-ESCALATION] This node cannot follow the chain ")

  /** The root logger's level now: no line below it is logged, but by a logger given a level of its own. */
  def rootLevel: Option[String] =
    LoggerFactory.getILoggerFactory match
      case context: LoggerContext =>
        Option(context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).getLevel).map(_.toString)
      case _ => None

  /** [[rootLevel]], where it keeps warnings out of the log. */
  def quietLevel: Option[String] = rootLevel.filter(l => l == "ERROR" || l == "OFF")

/** A log message made fit to hand to a model: one line, less what is or may be a secret.
  *
  * The rules lean towards taking out too much. A list of allowed message templates would be stricter still, but nearly
  * half of the node's warnings are interpolated strings, whose template is the finished text, and the arguments of the
  * others (an error's reason, a URL's host) are what the line is worth reading for. So what can carry a secret goes by
  * its place (after a URL's host, after a name such as `password` or `token`, the directories of a path), and then any
  * long run of mixed letters and digits goes whatever stands before it.
  */
private[mcp] object LogText:

  val MaxChars: Int = 400

  /** How much of a message is read before it is cut to [[MaxChars]]: redaction shortens a line. */
  private val ReadChars: Int = 1000

  private val Redacted = "[redacted]"

  // Every pattern is a run of one class or a bounded one, so none backtracks more than its bound.

  private val Url = "([A-Za-z][A-Za-z0-9+.-]{1,20})://([^\\s\"'<>]*)".r
  private val HostPort = "(?:[A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.%]+\\])(?::[0-9]{1,5})?".r

  /** `user:password@host` with no scheme before it. */
  private val UserInfo = "(?<![^\\s\"'(\\[=,/])[^\\s:@/\"'(\\[=,]{1,64}:(?!//)[^\\s]{1,256}@(?=[A-Za-z0-9\\[])".r

  private val QuotedPath = "([\"'])((?:/|[A-Za-z]:[\\\\/])[^\"']*)\\1".r
  private val WindowsPath = "(?<![A-Za-z0-9])(?:[A-Za-z]:[\\\\/]|\\\\\\\\)(?!/)[^\\s\"'<>;,()|:]+".r
  private val UnixPath = "(?<![\\w.\\]/])(?!(?<=:)//)~?/[^\\s\"'<>;,()|:]+".r

  private val Jwt = "eyJ[A-Za-z0-9_-]{4,}(?:\\.[A-Za-z0-9_-]*){1,4}".r

  /** What may stand between a secret's name and the secret. */
  private val Is = "\\\\?['\"]?(?:\\s{0,4}(?:[=:]>?|->)|\\s{1,4}(?:is|was)\\s)\\s{0,4}"

  /** Secrets that may hold spaces, so the rest of the line goes. */
  private val PhraseSecret =
    ("(?i)((?:password|passwd|pwd|pass[ _-]?phrase|mnemonic|(?:seed|recovery)[ _-]?phrase|authorization|cookie)" +
      s"[\\w-]{0,20}$Is).+").r

  /** `password hunter2`: with nothing between them, unless the next word is one that goes on a sentence. */
  private val BarePhrase =
    ("(?i)\\b(password|passwd|pwd|passphrase|mnemonic|seed phrase)\\s{1,4}" +
      "(?!(?:for|is|was|are|not|of|to|must|and|or|in|from|has|does|cannot|required|file|did|the)\\b|\\[redacted).+").r

  /** One word after a name, or a quoted text, closed or not; with the scheme before it, if there is one. */
  private val KeySecret =
    ("(?i)((?:secret|token|credential|(?:api|private|signing|access|auth|encryption)[ _-]?key)" +
      s"[\\w-]{0,20}$Is)(?:(?:bearer|basic|digest|token|apikey|api-key)\\s{1,4})?" +
      "(?:\\\\?\"[^\"]*+\"?|\\\\?'[^']*+'?|[^\\s,;&\"']+)").r

  /** `pass=x`, and `key=x` as in a URL's query that has lost its scheme. */
  private val ShortName = "(?i)\\b((?:pass\\s{0,4}[=:]|key=)\\s{0,4})[^\\s,;&\"']+".r

  private val AuthScheme = "(?i)\\b(bearer|basic)\\s{1,4}[A-Za-z0-9+/=._~-]{6,}".r

  /** `Token abc123`: only what holds a digit, or `unexpected token at line 3` would lose a word. */
  private val BareKey =
    "(?i)\\b(token|secret|(?:api|secret|private)[ _-]?key)\\s{1,4}(?=[^\\s0-9]{0,64}[0-9])[^\\s,;]{5,}".r

  /** Twelve words in a row such as a mnemonic's: lower case, 3 to 8 letters. */
  private val Mnemonic = "(?<![A-Za-z])(?:[a-z]{3,8}[\\s,]{1,3}){11,}[a-z]{3,8}(?![A-Za-z])".r

  /** A key, a hash and an id look the same. All go but an address, which is `0x` and 40 digits. */
  private val LongHex = "(?:0[xX])?[0-9a-fA-F]{32,}".r
  private val HexAddress = "0[xX][0-9a-fA-F]{40}".r

  private val LongRun = "[A-Za-z0-9+/_-]{20,}={0,2}".r
  private val Uuid = "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}".r

  private val TrailingToken = "[A-Za-z0-9+/=_.~-]*…$".r

  /** The scheme, host and port; the rest may be a key. A `file:` URL is left for the path rule. */
  private def url(scheme: String, rest: String): String =
    if scheme.equalsIgnoreCase("file") then s"$scheme:/${rest.dropWhile(_ == '/')}"
    else
      val text = rest.reverse.dropWhile(".,;:)]}".contains(_)).reverse
      val after = rest.drop(text.length)
      val end = text.indexWhere("/?#".contains(_)) match
        case -1 => text.length
        case n  => n
      val authority = text.take(end)
      val tail = text.drop(end)
      val host = authority.drop(authority.lastIndexOf('@') + 1)
      val user = if host.length < authority.length then s"$Redacted@" else ""
      // a password with a slash in it puts the @ after what looks like the host
      val shown = if HostPort.matches(host) && !tail.contains('@') then s"$user$host" else Redacted
      s"$scheme://$shown${if tail.length > 1 then s"/$Redacted" else tail}$after"

  /** `.../name` for a path of two parts or more; one part, as in `/10.0.0.1:30303`, stays. */
  private def lastPart(path: String): String =
    val parts = path.split("[/\\\\]").filter(_.nonEmpty)
    if parts.length < 2 then path else s".../${parts.last}"

  private def hex(run: String): String =
    if HexAddress.matches(run) then run
    else s"[${run.length - (if run.take(2).toLowerCase == "0x" then 2 else 0)} hex digits redacted]"

  /** Whether a run is a token by its look: a UUID, or a part of 16 or more with both letters and digits. The parts of a
    * name (`linux-amd64/java25`) are shorter, and a number or a class name is all of one kind.
    */
  private def opaque(run: String): Boolean =
    Uuid.findFirstIn(run).isDefined ||
      run
        .split("[-_/+=]")
        .exists(p => p.length >= 16 && p.exists(_.isDigit) && p.exists(_.isLetter) && !HexAddress.matches(p))

  extension (r: Regex)
    /** Every match replaced by the text `by` makes of it, taken as text and not as a pattern. */
    private def rewrite(by: Regex.Match => String): String => String =
      r.replaceAllIn(_, m => Regex.quoteReplacement(by(m)))

  // the places first, then the shapes: a rule that keeps part of a match leaves it to the rules after it
  private val steps: List[String => String] = List(
    Url.rewrite(m => url(m.group(1), m.group(2))),
    UserInfo.rewrite(_ => s"$Redacted@"),
    QuotedPath.rewrite(m => s"${m.group(1)}${lastPart(m.group(2))}${m.group(1)}"),
    WindowsPath.rewrite(m => lastPart(m.matched)),
    UnixPath.rewrite(m => lastPart(m.matched)),
    Jwt.rewrite(_ => Redacted),
    PhraseSecret.rewrite(m => s"${m.group(1)}$Redacted"),
    BarePhrase.rewrite(m => s"${m.group(1)} $Redacted"),
    KeySecret.rewrite(m => s"${m.group(1)}$Redacted"),
    ShortName.rewrite(m => s"${m.group(1)}$Redacted"),
    AuthScheme.rewrite(m => s"${m.group(1)} $Redacted"),
    BareKey.rewrite(m => s"${m.group(1)} $Redacted"),
    Mnemonic.rewrite(_ => Redacted),
    LongHex.rewrite(m => hex(m.matched)),
    LongRun.rewrite(m => if opaque(m.matched) then Redacted else m.matched)
  )

  /** `text` as one line of printable text, at most [[MaxChars]] long, less what may be a secret and the directories of
    * a path. Escape sequences and control characters go first, so none can split a secret in two and hide it from the
    * patterns.
    */
  def clean(text: String): String =
    val line = Sanitize.line(text, ReadChars)
    // a secret cut in two is no longer shaped like one: the piece at the cut goes. The ellipsis alone does not tell: it
    // also stands for the lines after the first
    val cut = line.length >= ReadChars || text.length >= ReadChars * Sanitize.InputFactor
    val whole = if cut && line.endsWith("…") then TrailingToken.replaceFirstIn(line, "…") else line
    val redacted = steps.foldLeft(whole)((s, step) => step(s))
    if redacted.length > MaxChars then redacted.take(MaxChars) + "..." else redacted

  private val Numbers = "(?:0x)?[0-9][0-9a-fA-F]*".r

  /** The message with its numbers taken out: two lines of one shape are a repeat. */
  def shape(message: String): String = Numbers.replaceAllIn(message, "#")
