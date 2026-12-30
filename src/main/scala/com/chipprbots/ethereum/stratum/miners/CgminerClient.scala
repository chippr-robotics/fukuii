package com.chipprbots.ethereum.stratum.miners

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets

import scala.concurrent.duration.*
import scala.util.Try
import scala.util.control.NonFatal

import org.json4s.*
import org.json4s.native.JsonMethods

import com.chipprbots.ethereum.console.Sanitize
import com.chipprbots.ethereum.stratum.StratumConnection

/** Why a call to a miner's API gave no answer, or a refusal.
  *
  * `sent` says whether the command may have reached the miner: a connection that was never made sent nothing, while a
  * write that timed out, or whose reply was too large or not JSON, may have been carried out. Such a write's outcome is
  * unknown, and it is never sent again: the next call reads the miner's state instead.
  */
enum CgminerFailure(val message: String, val sent: Boolean):
  /** Refused here, before anything was sent: what was asked cannot be put in a cgminer command. */
  case NotSent(why: String) extends CgminerFailure(why, sent = false)

  /** The deadline its round of calls shares had passed: nothing was sent. */
  case NoTime(command: String)
      extends CgminerFailure(s"no time is left for $command in this round of calls", sent = false)

  /** No connection: nothing was sent. */
  case Unreachable(why: String) extends CgminerFailure(s"unreachable: $why", sent = false)

  /** No whole reply within the call's deadline. */
  case TimedOut(after: FiniteDuration)
      extends CgminerFailure(s"no whole reply within ${after.toMillis} ms", sent = true)

  /** The reply passed the size cap: the rest is not read. */
  case Oversize(limit: Int) extends CgminerFailure(s"the reply passed $limit bytes", sent = true)

  /** The reply is not a JSON object, or lacks what the command answers with. */
  case Malformed(why: String) extends CgminerFailure(s"malformed reply: $why", sent = true)

  /** The connection dropped after the request was sent, before a whole reply: the command may have been carried out. */
  case Dropped(why: String) extends CgminerFailure(s"the connection dropped after the request: $why", sent = true)

  /** The miner answered `STATUS` E or F: its code and message (e.g. 45, access denied). */
  case Refused(code: Int, msg: String) extends CgminerFailure(s"refused ($code): $msg", sent = true)

/** `version`: the miner software and its API. */
final case class CgVersion(miner: String, api: String)

/** `summary`, the whole miner.
  *
  * @param hashrate5m
  *   hashes a second over five minutes (`MHS 5m`, or `GHS 5m`); None where the miner reports none
  * @param hashrateAverage
  *   hashes a second since it started (`MHS av`)
  */
final case class CgSummary(
    elapsedSeconds: Long,
    hashrate5m: Option[Double],
    hashrateAverage: Option[Double],
    accepted: Long,
    rejected: Long,
    stale: Long,
    hardwareErrors: Long,
    foundBlocks: Long
)

/** One pool of `pools`.
  *
  * @param index
  *   `POOL`: the number `switchpool`, `enablepool`, `disablepool` and `removepool` take
  * @param stratumActive
  *   `Stratum Active`: the miner holds a stratum connection to it and works for it
  */
final case class CgPool(
    index: Int,
    url: String,
    user: String,
    status: String,
    priority: Int,
    stratumActive: Boolean,
    accepted: Long,
    rejected: Long,
    stale: Long
)

object CgPool:

  /** The pool the miner works for: of those with `Stratum Active`, the best by priority (the lowest, then the lowest
    * number); else the first by priority that is `Alive`; None where neither. A pool may be `Dead` and still active:
    * cgminer keeps the stratum flag of the pool it last held (the lab ASIC's recorded reply shows it). Firmware that
    * flags more than one (a failover pool held open) works for the best of them.
    */
  def active(pools: Seq[CgPool]): Option[CgPool] =
    def best(ps: Seq[CgPool]): Option[CgPool] = ps.sortBy(p => (p.priority, p.index)).headOption
    best(pools.filter(_.stratumActive)).orElse(best(pools.filter(_.status.equalsIgnoreCase("Alive"))))

/** One device of `devs`. `temperature` is None where the miner reports none (0, or no field). */
final case class CgDevice(
    index: Int,
    name: String,
    enabled: Boolean,
    status: String,
    temperature: Option[Double],
    hashrate5m: Option[Double]
)

/** What `stats` says of temperatures and fans (the `temp*` and `fan*` fields some firmware writes there). Empty where
  * the firmware writes none: the lab ASIC's `stats` has neither.
  */
final case class CgStats(temperatures: Vector[Double], fans: Vector[Int])

/** A bounded client of the cgminer JSON API (spec 031 FR-068, `contracts/observability.md` § Miner management): JSON
  * over TCP, one connection per call, the reply ended by a NUL byte (or the miner closing the connection).
  *
  * Each call has a connect timeout and a deadline for the whole reply, however slowly it arrives, and a cap on the
  * reply's size. A write is sent once: there is no retry anywhere here. A write whose reply did not arrive whole may
  * have been carried out ([[CgminerFailure.sent]]); the caller reads `pools` next, never the write again.
  *
  * Nothing here logs: the caller says what it did, and a pool's password is never part of any message this returns.
  * Blocking; call it off any frame or probe thread.
  *
  * @param until
  *   a deadline (`System.nanoTime`) shared by every call of this client, on top of each call's own: a poll's calls
  *   together take no longer than it. A call begun after it sends nothing.
  */
final class CgminerClient(
    val host: String,
    val port: Int,
    settings: CgminerClient.Settings = CgminerClient.Settings(),
    until: Option[Long] = None
):
  import CgminerClient.*

  def version(): Either[CgminerFailure, CgVersion] =
    read("version", "VERSION").map { entries =>
      val v = entries.headOption.getOrElse(JObject())
      CgVersion(
        str(v, "CGMiner").orElse(str(v, "BMMiner")).orElse(str(v, "SGMiner")).getOrElse("unknown"),
        str(v, "API").getOrElse("unknown")
      )
    }

  def summary(): Either[CgminerFailure, CgSummary] =
    read("summary", "SUMMARY").flatMap { entries =>
      entries.headOption.toRight(CgminerFailure.Malformed("SUMMARY is empty")).map { s =>
        CgSummary(
          elapsedSeconds = long(s, "Elapsed"),
          hashrate5m = hashrate(s, "5m"),
          hashrateAverage = hashrate(s, "av"),
          accepted = long(s, "Accepted"),
          rejected = long(s, "Rejected"),
          stale = long(s, "Stale"),
          hardwareErrors = long(s, "Hardware Errors"),
          foundBlocks = long(s, "Found Blocks")
        )
      }
    }

  def pools(): Either[CgminerFailure, Vector[CgPool]] =
    read("pools", "POOLS").map(
      _.take(MaxEntries).map { p =>
        CgPool(
          index = long(p, "POOL").toInt,
          url = str(p, "URL").getOrElse(""),
          user = str(p, "User").getOrElse(""),
          status = str(p, "Status").getOrElse("unknown"),
          priority = long(p, "Priority").toInt,
          stratumActive = bool(p, "Stratum Active"),
          accepted = long(p, "Accepted"),
          rejected = long(p, "Rejected"),
          stale = long(p, "Stale")
        )
      }
    )

  def devs(): Either[CgminerFailure, Vector[CgDevice]] =
    read("devs", "DEVS").map(
      _.take(MaxEntries).zipWithIndex.map { (d, i) =>
        val kind = Seq("ASC", "GPU", "PGA").find(k => d.obj.exists(_._1 == k))
        CgDevice(
          index = kind.fold(i)(k => long(d, k).toInt),
          name = (kind.getOrElse("DEV") + " " + str(d, "Name").getOrElse("")).trim,
          enabled = str(d, "Enabled").forall(_.equalsIgnoreCase("Y")),
          status = str(d, "Status").getOrElse("unknown"),
          temperature = number(d, "Temperature").filter(_ > 0),
          hashrate5m = hashrate(d, "5m")
        )
      }
    )

  def stats(): Either[CgminerFailure, CgStats] =
    read("stats", "STATS").map { entries =>
      val fields = entries.flatMap(_.obj)
      CgStats(
        temperatures = fields
          .collect { case (k, v) if TempKey.matches(k) => numeric(v) }
          .flatten
          .filter(t => t > 0 && t < 200)
          .take(MaxEntries),
        fans = fields
          .collect { case (k, v) if FanKey.matches(k) => numeric(v) }
          .flatten
          .map(_.round.toInt)
          .filter(_ > 0)
          .take(MaxEntries)
      )
    }

  // ---- writes: each sent once ------------------------------------------------------------------------------------

  /** Adds a pool. A comma or a backslash in any of the three is refused before anything is sent: cgminer splits its
    * parameter at commas and reads a backslash as an escape. The password is in no message this returns.
    */
  def addPool(url: String, user: String, pass: String): Either[CgminerFailure, String] =
    CgminerClient.poolRefusal(url, user, pass) match
      case Some(why) => Left(CgminerFailure.NotSent(why))
      case None      => masked(pass)(write("addpool", Some(s"$url,$user,$pass")))

  def switchPool(index: Int): Either[CgminerFailure, String] = write("switchpool", Some(index.toString))
  def enablePool(index: Int): Either[CgminerFailure, String] = write("enablepool", Some(index.toString))
  def disablePool(index: Int): Either[CgminerFailure, String] = write("disablepool", Some(index.toString))
  def removePool(index: Int): Either[CgminerFailure, String] = write("removepool", Some(index.toString))

  /** Restarts the miner software. cgminer may close or reset the connection with no reply as it goes, once the request
    * is written: that is success. Otherwise its answer must be cgminer's own (api.c's `dorestart`): `RESTART` to a
    * plain request, `{"STATUS":"RESTART","id":1}` to a JSON one, or a STATUS section that is not an error (a firmware
    * that answers in the usual form). Any other reply is a failure, never taken for a restart.
    */
  def restart(): Either[CgminerFailure, String] =
    exchange("restart", None) match
      case Left(CgminerFailure.Dropped(_))                     => Right("restarting")
      case Right(reply) if reply.trim.isEmpty                  => Right("restarting")
      case Right(reply) if CgminerClient.isRestartReply(reply) => Right("restarting")
      case Right(reply) =>
        parseObject(reply) match
          case Right(o) if field(o, "STATUS").contains(JString("RESTART")) => Right("restarting")
          case Right(o) if statusEntry(o).isDefined                        => status(o).map(_ => "restarting")
          case _ =>
            Left(
              CgminerFailure.Malformed(
                s"not cgminer's restart answer: ${told(reply.trim)}"
              )
            )
      case Left(f) => Left(f)

  private def write(command: String, parameter: Option[String]): Either[CgminerFailure, String] =
    call(command, parameter).map(o => statusMessage(o).getOrElse(command))

  // ---- the exchange ----------------------------------------------------------------------------------------------

  private def read(command: String, section: String): Either[CgminerFailure, Vector[JObject]] =
    call(command, None).flatMap { o =>
      o.obj.collectFirst { case (`section`, JArray(items)) => items.collect { case j: JObject => j }.toVector } match
        case Some(items) => Right(items)
        case None        => Left(CgminerFailure.Malformed(s"no $section in the reply to $command"))
    }

  /** One command, its reply as a JSON object, a STATUS of E or F a refusal. */
  private[miners] def call(command: String, parameter: Option[String]): Either[CgminerFailure, JObject] =
    exchange(command, parameter).flatMap { reply =>
      if reply.trim.isEmpty then Left(CgminerFailure.Malformed(s"an empty reply to $command"))
      else parseObject(reply).flatMap(o => status(o).map(_ => o))
    }

  /** Connects, sends the request, and reads to the first NUL or the end of the stream, within the deadline and the cap.
    */
  private def exchange(command: String, parameter: Option[String]): Either[CgminerFailure, String] =
    val deadline = until.foldLeft(System.nanoTime() + settings.callTimeout.toNanos)(_ min _)
    val left = (deadline - System.nanoTime()) / 1_000_000L
    if left <= 0 then Left(CgminerFailure.NoTime(command))
    else
      val socket = new Socket()
      // cgminer reads one request a connection and answers; the request is not followed by a half-close, which some
      // firmware takes for the client going away
      var written = false
      try
        connect(socket, left.min(settings.connectTimeout.toMillis)).flatMap { _ =>
          val out = socket.getOutputStream
          out.write(request(command, parameter).getBytes(StandardCharsets.UTF_8))
          out.flush()
          written = true
          readReply(socket, deadline)
        }
      catch
        case e: SocketException if written => Left(CgminerFailure.Dropped(reason(e)))
        case NonFatal(e)                   => Left(CgminerFailure.Malformed(reason(e)))
      finally Try(socket.close()): Unit

  private def connect(socket: Socket, timeoutMillis: Long): Either[CgminerFailure, Unit] =
    try Right(socket.connect(new InetSocketAddress(host, port), timeoutMillis.toInt.max(1)))
    catch
      case _: SocketTimeoutException =>
        Left(CgminerFailure.Unreachable(s"no connection within $timeoutMillis ms"))
      case NonFatal(e) => Left(CgminerFailure.Unreachable(reason(e)))

  /** The reply's bytes up to the first NUL, or to the end of the stream; each read waits only for what is left of the
    * deadline, so a miner that sends a byte at a time cannot hold the call past it.
    */
  private def readReply(socket: Socket, deadline: Long): Either[CgminerFailure, String] =
    val in = socket.getInputStream
    val reply = new ByteArrayOutputStream()
    val buffer = new Array[Byte](4096)
    @scala.annotation.tailrec
    def loop(): Either[CgminerFailure, String] =
      val left = (deadline - System.nanoTime()) / 1_000_000L
      if left <= 0 then Left(CgminerFailure.TimedOut(settings.callTimeout))
      else
        socket.setSoTimeout(left.toInt.max(1))
        val n =
          try in.read(buffer)
          catch case _: SocketTimeoutException => -2
        if n == -2 then Left(CgminerFailure.TimedOut(settings.callTimeout))
        else if n < 0 then Right(new String(reply.toByteArray, StandardCharsets.UTF_8))
        else
          val nul = buffer.indexWhere(_ == 0) match
            case i if i >= 0 && i < n => i
            case _                    => -1
          val take = if nul >= 0 then nul else n
          if reply.size() + take > settings.maxReplyBytes then Left(CgminerFailure.Oversize(settings.maxReplyBytes))
          else
            reply.write(buffer, 0, take)
            if nul >= 0 then Right(new String(reply.toByteArray, StandardCharsets.UTF_8)) else loop()
    loop()

object CgminerClient:

  /** cgminer's answer to a plain `restart` (api.c's `_RESTART`), less the NUL that ends it. */
  private[miners] def isRestartReply(reply: String): Boolean = reply.trim == "RESTART"

  /** @param connectTimeout
    *   the most a connection is waited for
    * @param callTimeout
    *   the most a whole call takes, from the connect to the reply's end, however slowly the reply arrives
    * @param maxReplyBytes
    *   the largest reply read: a `stats` of a large rig is a few kilobytes
    */
  /** Why `addpool` cannot carry this url, user and password, checked before anything is sent: cgminer splits its
    * parameter at commas and reads a backslash as an escape. None where it can.
    */
  def poolRefusal(url: String, user: String, pass: String): Option[String] =
    if Seq(url, user, pass).exists(_.contains(',')) then
      Some("a pool's url, user and password must not contain a comma")
    else if Seq(url, user, pass).exists(_.contains('\\')) then
      Some("a pool's url, user and password must not contain a backslash")
    else if Seq(url, user, pass).exists(_.exists(_.isControl)) then
      Some("a pool's url, user and password must not contain a control character")
    else None

  final case class Settings(
      connectTimeout: FiniteDuration = 2.seconds,
      callTimeout: FiniteDuration = 5.seconds,
      maxReplyBytes: Int = 256 * 1024
  )

  /** The pools, devices, temperatures and fans kept of one reply. */
  val MaxEntries: Int = 64

  /** The longest text kept of any field the miner writes. */
  val MaxText: Int = 200

  private val TempKey = """(?i)temp(_?(chip|pcb|board|in|out))?\d*""".r
  private val FanKey = """(?i)fan\d+""".r

  /** `{"command":"…","parameter":"…"}`, its strings escaped. */
  private[miners] def request(command: String, parameter: Option[String]): String =
    val fields = Seq("command" -> JString(command)) ++ parameter.map(p => "parameter" -> JString(p))
    JsonMethods.compact(JsonMethods.render(JObject(fields.toList)))

  /** The deepest nesting parsed: the parser recurses, and a reply of a few kilobytes of `[` would overflow its stack.
    */
  val MaxDepth: Int = 32

  private[miners] def parseObject(reply: String): Either[CgminerFailure, JObject] =
    if depth(reply) > MaxDepth then Left(CgminerFailure.Malformed(s"nested deeper than $MaxDepth"))
    else
      // Try leaves a StackOverflowError alone; the depth above keeps the parser from one
      Try(JsonMethods.parse(reply.trim)).toOption match
        case Some(o: JObject) => Right(o)
        case Some(_)          => Left(CgminerFailure.Malformed("not a JSON object"))
        case None             => Left(CgminerFailure.Malformed("not JSON"))

  /** The deepest nesting of `[` and `{` in `text`, outside its strings. */
  private[miners] def depth(text: String): Int =
    var deepest = 0
    var level = 0
    var inString = false
    var escaped = false
    text.foreach { c =>
      if inString then
        if escaped then escaped = false
        else if c == '\\' then escaped = true
        else if c == '"' then inString = false
      else
        c match
          case '"' => inString = true
          case '[' | '{' =>
            level += 1
            deepest = deepest.max(level)
          case ']' | '}' => level = (level - 1).max(0)
          case _         => ()
    }
    deepest

  /** The first STATUS entry: E or F is a refusal with its code and message. */
  private def status(o: JObject): Either[CgminerFailure, Unit] =
    statusEntry(o) match
      case Some(s) =>
        str(s, "STATUS") match
          case Some("E" | "F") => Left(CgminerFailure.Refused(long(s, "Code").toInt, said(s).getOrElse("")))
          case _               => Right(())
      case None => Right(())

  private def statusEntry(o: JObject): Option[JObject] =
    o.obj.collectFirst { case ("STATUS", JArray(items)) => items.collectFirst { case j: JObject => j } }.flatten

  private def statusMessage(o: JObject): Option[String] = statusEntry(o).flatMap(said)

  /** The shortest password searched for in a reply: a shorter one (point-here's `x`) is no secret, and replacing it
    * everywhere would garble the message.
    */
  val MinMasked: Int = 4

  /** A result, its messages without `secret`: cgminer may echo addpool's parameter in what it answers. */
  private def masked(secret: String)(result: Either[CgminerFailure, String]): Either[CgminerFailure, String] =
    def hide(text: String): String = if secret.length < MinMasked then text else text.replace(secret, "***")
    result match
      case Right(said)                             => Right(hide(said))
      case Left(CgminerFailure.Refused(code, msg)) => Left(CgminerFailure.Refused(code, hide(msg)))
      case Left(CgminerFailure.Malformed(why))     => Left(CgminerFailure.Malformed(hide(why)))
      case Left(CgminerFailure.Unreachable(why))   => Left(CgminerFailure.Unreachable(hide(why)))
      case Left(CgminerFailure.Dropped(why))       => Left(CgminerFailure.Dropped(hide(why)))
      case Left(other)                             => Left(other)

  // Every text the miner (or its socket) supplies is truncated and reaches the logs and the TUI. One that is only shown
  // loses all that is not drawn, before [[masked]] looks for the password in it. A field (`str`) keeps its characters but
  // for the control ones, since a pool's URL and user are compared with the config's and the caller's.
  private def told(text: String): String = Sanitize.joined(text, MaxText)

  private def reason(e: Throwable): String = told(Option(e.getMessage).getOrElse(e.getClass.getSimpleName))

  private def said(status: JObject): Option[String] = field(status, "Msg").collect {
    case JString(s) => told(s)
    case JInt(n)    => n.toString
  }

  private def field(o: JObject, key: String): Option[JValue] = o.obj.collectFirst { case (`key`, v) => v }

  private def str(o: JObject, key: String): Option[String] = field(o, key).collect {
    case JString(s) => StratumConnection.sanitize(s.take(MaxText))
    case JInt(n)    => n.toString
  }

  private def bool(o: JObject, key: String): Boolean = field(o, key).exists {
    case JBool(b)   => b
    case JString(s) => s.equalsIgnoreCase("true") || s.equalsIgnoreCase("Y")
    case _          => false
  }

  private def numeric(v: JValue): Option[Double] = v match
    case JDouble(d)  => Some(d)
    case JDecimal(d) => Some(d.toDouble)
    case JInt(n)     => Some(n.toDouble)
    case JLong(n)    => Some(n.toDouble)
    case JString(s)  => s.trim.toDoubleOption
    case _           => None

  private def number(o: JObject, key: String): Option[Double] = field(o, key).flatMap(numeric)

  private def long(o: JObject, key: String): Long = number(o, key).fold(0L)(_.toLong)

  private val Si: Map[Char, Double] = Map('K' -> 1e3, 'M' -> 1e6, 'G' -> 1e9, 'T' -> 1e12, 'P' -> 1e15)

  /** A hash rate as the miner writes it under `MHS <window>`, `GHS <window>` or `KHS <window>`, in hashes a second: a
    * number in the key's unit, or a string with its own unit (`"138.9773M"`, as the lab ASIC writes it).
    */
  private[miners] def hashrate(o: JObject, window: String): Option[Double] =
    Seq("MHS" -> 1e6, "GHS" -> 1e9, "KHS" -> 1e3).iterator
      .flatMap((unit, scale) =>
        field(o, s"$unit $window").flatMap {
          case JString(s) =>
            val t = s.trim
            t.lastOption.flatMap(c => Si.get(c.toUpper)) match
              case Some(own) => t.dropRight(1).trim.toDoubleOption.map(_ * own)
              case None      => t.toDoubleOption.map(_ * scale)
          case v => numeric(v).map(_ * scale)
        }
      )
      .nextOption()
      .filter(h => h >= 0 && !h.isNaN && !h.isInfinite)

/** The writes of `miner <name> …`, each one cgminer command. */
enum MinerWrite(val word: String):

  /** Never the password: a write may be logged or shown. */
  override def toString: String = this match
    case MinerWrite.AddPool(url, user, _) => s"AddPool($url, $user, ***)"
    case other                            => s"${other.word}"

  case AddPool(url: String, user: String, pass: String) extends MinerWrite("addpool")
  case SwitchPool(index: Int) extends MinerWrite("switchpool")
  case EnablePool(index: Int) extends MinerWrite("enablepool")
  case DisablePool(index: Int) extends MinerWrite("disablepool")
  case RemovePool(index: Int) extends MinerWrite("removepool")
  case Restart extends MinerWrite("restart")
