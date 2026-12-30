package com.chipprbots.ethereum.jsonrpc.mcp

import cats.effect.IO

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.pretty
import org.json4s.native.JsonMethods.render
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.console.MinerRow
import com.chipprbots.ethereum.console.Sanitize
import com.chipprbots.ethereum.console.StratumReader
import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.jsonrpc.JsonRpcError
import com.chipprbots.ethereum.jsonrpc.McpDependencies
import com.chipprbots.ethereum.jsonrpc.McpService.McpToolAnnotations
import com.chipprbots.ethereum.jsonrpc.PoolJsonMethodsImplicits
import com.chipprbots.ethereum.jsonrpc.PoolService
import com.chipprbots.ethereum.jsonrpc.PoolService.*
import com.chipprbots.ethereum.jsonrpc.serialization.JsonEncoder
import com.chipprbots.ethereum.jsonrpc.serialization.JsonMethodDecoder
import com.chipprbots.ethereum.stratum.StratumConnection
import com.chipprbots.ethereum.stratum.StratumMetrics
import com.chipprbots.ethereum.stratum.StratumPool
import com.chipprbots.ethereum.stratum.miners.ManagedMiners
import com.chipprbots.ethereum.stratum.miners.MinerWrite

/** The stratum service and its managed miners as the MCP tools see them (B-896, spec 031 FR-068).
  *
  * @param pool
  *   the stratum service where it is enabled: what `pool_*` reads
  * @param miners
  *   the operator's managed miners, where `managed-miners` lists any
  * @param refusal
  *   why this node runs no stratum whatever its config says (a chain other than ETC, or a role that does not mine);
  *   None where it may run it
  * @param coinbase
  *   the coinbase an operator chose (`CoinbaseProvider.workEtherbase`): point-here's default user
  * @param minerWrites
  *   `fukuii.network.rpc.mcp.miner-writes`: the miner write tools refuse, sending nothing, unless it is true
  * @param writeDeadline
  *   the whole of one write, its lock wait included ([[McpStratum.WriteDeadline]]; shorter in tests)
  */
final case class McpStratum(
    pool: Option[StratumPool] = None,
    miners: Option[ManagedMiners] = None,
    refusal: Option[String] = None,
    coinbase: () => Option[Address] = () => None,
    minerWrites: Boolean = false,
    writeDeadline: FiniteDuration = McpStratum.WriteDeadline
):
  /** The `pool` namespace's service over the same pool: `pool_*`'s reads, its checks and its answers. */
  lazy val service: PoolService = new PoolService(if refusal.isEmpty then pool else None)

  /** Why the stratum tools have nothing to read: Left, the answer. */
  def running: Either[String, StratumPool] =
    refusal match
      case Some(why) => Left(s"${McpStratum.NotEnabled}: $why.")
      case None      => pool.toRight(s"${McpStratum.NotEnabled} on this node: ${McpStratum.EnableHint}.")

  /** The managed miners, or why there are none: Left, the answer. */
  def managed: Either[String, ManagedMiners] =
    running.flatMap(_ => miners.toRight(McpStratum.NoMiners))

object McpStratum:

  /** The whole of a write, its wait for the miner's lock included: below the HTTP server's 20 s request timeout, so the
    * caller hears how it ended.
    *
    * Here and not in [[McpStratumTools]], whose own initialiser reads this object ([[MinerWritesKey]]): with either
    * object's initialiser in need of the other's, the one that came second was read before its values were set, and the
    * write tools were described as "off unless null = true" (B-1279). Nothing in this object may use that one while it
    * is initialised.
    */
  val WriteDeadline: FiniteDuration = 15.seconds

  val Off: McpStratum = McpStratum()

  /** The opt-in of the miner write tools. */
  val MinerWritesKey: String = "fukuii.network.rpc.mcp.miner-writes"

  val NotEnabled: String = "Stratum is not enabled"

  val EnableHint: String =
    "set fukuii.mining.stratum.enabled = true and restart (ETC and Mordor proof-of-work only)"

  val NoMiners: String =
    "No managed miners are configured: list them in fukuii.mining.stratum.managed-miners (stratum must be enabled) " +
      "and restart."

  /** [[MinerWritesKey]] under the `fukuii` block (`instanceConfig.config`); a value that is not a boolean refuses the
    * start, as any wrong config type does.
    */
  def minerWritesOf(fukuii: com.typesafe.config.Config): Boolean =
    val key = MinerWritesKey.stripPrefix("fukuii.")
    fukuii.hasPath(key) && fukuii.getBoolean(key)

  /** What the start logs about the miner writes: Left a warning, Right an INFO line. `exposedOn`, the HTTP or WebSocket
    * endpoints that serve `mcp` on an address that is not loopback.
    */
  def writesNotices(minerWrites: Boolean, exposedOn: Seq[String]): Seq[Either[String, String]] =
    if !minerWrites then Nil
    else
      Right(
        s"$MinerWritesKey = true: the MCP miner write tools may change managed miners that have write = true"
      ) +: exposedOn.map(t =>
        Left(
          s"$MinerWritesKey = true and the $t endpoint serves mcp on an address that is not loopback: any caller that " +
            "reaches it may point, restore or restart your miners. Serve mcp on loopback or IPC, or with client " +
            "certificates (tls.client-auth = need)"
        )
      )

  val WritesOff: String =
    s"MCP miner writes are off ($MinerWritesKey = false): nothing was sent. Set it to true and restart to allow them; " +
      "each miner also needs write = true in fukuii.mining.stratum.managed-miners."

/** The stratum tools (B-896). The reads answer what the `pool` RPC answers, through [[PoolService]] and its encoders,
  * and what the TUI's Miners panel shows, through [[StratumReader.minerRow]]. The writes call the functions the TUI's
  * `miner` action calls ([[ManagedMiners]]), each sent once, on a blocking thread.
  */
object McpStratumTools:

  private val log = LoggerFactory.getLogger("com.chipprbots.ethereum.jsonrpc.mcp.McpStratumTools")

  // the reads answer from this node's own state, the managed miners' last poll included: a closed world
  private val readOnly = Some(McpToolAnnotations(readOnlyHint = Some(true), openWorldHint = Some(false)))
  private val readOnlyIdempotent =
    Some(McpToolAnnotations(readOnlyHint = Some(true), idempotentHint = Some(true), openWorldHint = Some(false)))
  private val destructive = Some(
    McpToolAnnotations(
      readOnlyHint = Some(false),
      destructiveHint = Some(true),
      idempotentHint = Some(false),
      openWorldHint = Some(true)
    )
  )

  private def obj(props: (String, JValue)*): JValue = JObject(props.toList)
  private def prop(kind: String, description: String): JValue = ("type" -> kind) ~ ("description" -> description)
  private def schema(required: List[String], props: (String, JValue)*): JValue =
    ("type" -> "object") ~ ("properties" -> obj(props*)) ~ ("required" -> required)

  private val nameProp = "name" -> prop("string", "The miner's name in fukuii.mining.stratum.managed-miners")
  private val expectUrlProp = "expect_url" -> prop(
    "string",
    "The URL of the pool as stratum_miner showed it just now: nothing is sent where the miner's pools say otherwise"
  )
  private val expectUserProp =
    "expect_user" -> prop("string", "The user of that pool as stratum_miner showed it just now")

  // ---- definitions ------------------------------------------------------------------------------------------------

  val Status = "stratum_status"
  val Workers = "stratum_workers"
  val FoundBlocks = "stratum_found_blocks"
  val Bans = "stratum_bans"
  val Miners = "stratum_miners"
  val Miner = "stratum_miner"
  val PointHere = "stratum_miner_point_here"
  val Restore = "stratum_miner_restore"
  val Restart = "stratum_miner_restart"
  val EnablePool = "stratum_miner_enable_pool"
  val DisablePool = "stratum_miner_disable_pool"

  /** The write tools: each refused, with nothing sent, unless [[McpStratum.MinerWritesKey]] is true. */
  val WriteTools: Set[String] = Set(PointHere, Restore, Restart, EnablePool, DisablePool)

  private val writeNote =
    s" A write: off unless ${McpStratum.MinerWritesKey} = true and the miner has write = true; sent once, never retried."

  val definitions: List[McpToolDefinition] = List(
    McpToolDefinition(
      Status,
      Some(
        "Stratum service status, as pool_status: listeners, sessions, workers, shares per minute, the current job " +
          "and head height, draining, the event outbox, plus the workers' hashrate estimate and the quiet re-send " +
          "and fresh-job counters"
      ),
      annotations = readOnly
    ),
    McpToolDefinition(
      Workers,
      Some("Stratum workers, as pool_workers: per (login, worker) sessions, shares and hashrate estimate"),
      inputSchema = Some(
        schema(
          Nil,
          "login" -> prop("string", "Only this login address (0x and 40 hex digits)"),
          "limit" -> prop("integer", s"Page size, 1 to $MaxLimit (default $DefaultLimit)"),
          "offset" -> prop("integer", "Workers to skip (default 0)")
        )
      ),
      annotations = readOnly
    ),
    McpToolDefinition(
      FoundBlocks,
      Some("Blocks found by stratum sessions, as pool_foundBlocks: height, hash, login, worker and status"),
      inputSchema = Some(
        schema(
          Nil,
          "fromHeight" -> prop("integer", "The lowest height listed"),
          "limit" -> prop("integer", s"At most this many, 1 to $MaxLimit (default $DefaultLimit)")
        )
      ),
      annotations = readOnly
    ),
    McpToolDefinition(
      Bans,
      Some("Stratum bans, as pool_bans: key, reason and when each ends"),
      inputSchema = Some(
        schema(
          Nil,
          "limit" -> prop("integer", s"Page size, 1 to $MaxLimit (default $DefaultLimit)"),
          "offset" -> prop("integer", "Bans to skip (default 0)")
        )
      ),
      annotations = readOnly
    ),
    McpToolDefinition(
      Miners,
      Some(
        "The managed (cgminer) miners as their last poll found them: reachable, hashrate, shares, active pool and " +
          "whether it is this node, and any point-here record"
      ),
      annotations = readOnly
    ),
    McpToolDefinition(
      Miner,
      Some(
        "One managed miner in detail: its pools (number, URL, user, status, active, this node), devices, " +
          "temperatures, fans, uptime and its point-here record"
      ),
      inputSchema = Some(schema(List("name"), nameProp)),
      annotations = readOnlyIdempotent
    ),
    McpToolDefinition(
      PointHere,
      Some(
        "Point a managed miner at this node's stratum: adds this node's plaintext ethproxy listener as " +
          "<coinbase>.<miner name> unless listed, switches to it, and records the pool it worked for so " +
          "stratum_miner_restore can switch back. expect_url and expect_user are its active pool as stratum_miner " +
          "showed it. The URL and user are not arguments: for another, use the terminal dashboard's miner action." +
          writeNote
      ),
      inputSchema = Some(
        schema(
          List("name", "expect_url", "expect_user"),
          nameProp,
          expectUrlProp,
          expectUserProp
        )
      ),
      annotations = destructive
    ),
    McpToolDefinition(
      Restore,
      Some(
        "Switch a managed miner back to the pool point-here recorded, and remove this node's pool where point-here " +
          "added it." + writeNote
      ),
      inputSchema = Some(schema(List("name"), nameProp)),
      annotations = destructive
    ),
    McpToolDefinition(
      Restart,
      Some(
        "Restart a managed miner's cgminer: it stops hashing for about a minute, and a pool added and not saved is " +
          "gone. Not idempotent: after a timeout, read stratum_miner before calling it again." + writeNote
      ),
      inputSchema = Some(schema(List("name"), nameProp)),
      annotations = destructive
    ),
    McpToolDefinition(
      EnablePool,
      Some(
        "Enable pool <pool> of a managed miner; expect_url and expect_user are that pool as stratum_miner showed it." +
          writeNote
      ),
      inputSchema = Some(
        schema(
          List("name", "pool", "expect_url", "expect_user"),
          nameProp,
          "pool" -> prop("integer", "The pool's number"),
          expectUrlProp,
          expectUserProp
        )
      ),
      annotations = destructive
    ),
    McpToolDefinition(
      DisablePool,
      Some(
        "Disable pool <pool> of a managed miner (refused for the pool it works for); expect_url and expect_user " +
          "are that pool as stratum_miner showed it." + writeNote
      ),
      inputSchema = Some(
        schema(
          List("name", "pool", "expect_url", "expect_user"),
          nameProp,
          "pool" -> prop("integer", "The pool's number"),
          expectUrlProp,
          expectUserProp
        )
      ),
      annotations = destructive
    )
  )

  val names: Set[String] = definitions.map(_.name).toSet

  /** Each tool's arguments, from its input schema. */
  private val accepted: Map[String, Set[String]] = definitions.map(d => d.name -> d.argumentNames).toMap

  /** Why `args` are not what tool `name` takes: Left, the refusal. */
  private def checked(name: String, args: Option[JValue]): Either[String, Option[JValue]] =
    checkArguments(name, accepted.getOrElse(name, Set.empty), args)

  /** `args` for a tool that takes `accepted`: any other argument is refused, never ignored, as an answer that ignored
    * it would be to another question.
    */
  private[mcp] def checkArguments(
      name: String,
      accepted: Set[String],
      args: Option[JValue]
  ): Either[String, Option[JValue]] =
    args match
      case None | Some(JNothing) | Some(JNull) => Right(None)
      case Some(o: JObject) =>
        val unknown = o.obj.map(_._1).filterNot(accepted.contains)
        Either.cond(
          unknown.isEmpty,
          Some(o),
          s"$name takes no argument ${unknown.map(clean(_, 64)).mkString(", ")}: it takes " +
            (if accepted.isEmpty then "none" else accepted.toSeq.sorted.mkString(", "))
        )
      case Some(_) => Left(s"$name: arguments must be an object")

  /** Runs tool `name`, one of [[names]]; any other name is answered `Unknown tool`. */
  def execute(name: String, rawArgs: Option[JValue], deps: McpDependencies): IO[String] =
    val s = deps.stratum
    checked(name, rawArgs) match
      case Left(why) if names.contains(name) => IO.raiseError(new McpArgumentError(why))
      case other                             => run(name, other.getOrElse(None), s)

  private def run(name: String, args: Option[JValue], s: McpStratum): IO[String] =
    name match
      case Status      => status(s)
      case Workers     => read(s, args, PoolJsonMethodsImplicits.pool_workers)(s.service.workers)
      case FoundBlocks => read(s, args, PoolJsonMethodsImplicits.pool_foundBlocks)(s.service.foundBlocks)
      case Bans        => read(s, args, PoolJsonMethodsImplicits.pool_bans)(s.service.bans)
      case Miners      => miners(s)
      case Miner       => miner(s, args)
      case PointHere   => write(s, name, args)(pointHere(s, args))
      case Restore     => write(s, name, args)((m, until) => m.restore(string(args, "name"), Some(until)))
      case Restart =>
        write(s, name, args)((m, until) => m.command(string(args, "name"), MinerWrite.Restart, None, Some(until)))
      case EnablePool  => write(s, name, args)(numbered(args, MinerWrite.EnablePool(_)))
      case DisablePool => write(s, name, args)(numbered(args, MinerWrite.DisablePool(_)))
      case other       => IO.pure(s"Unknown tool: ${clean(other, 64)}")

  // ---- reads ------------------------------------------------------------------------------------------------------

  private def json(v: JValue): String = pretty(render(v))

  private def status(s: McpStratum): IO[String] =
    s.running match
      case Left(why) => IO.pure(why)
      case Right(pool) =>
        s.service.status(PoolStatusRequest()).flatMap {
          case Left(e) => IO.raiseError(McpToolError.of(e))
          case Right(r) =>
            IO.blocking {
              val workers = pool.stats.snapshot
              val hashrate = workers.map(_.hashrateEstimate).sum
              s"""Stratum status:
                |  Serving (listeners bound): ${pool.isServing}
                |  Workers' hashrate estimate: $hashrate H/s (${workers.size} workers, 10-minute window)
                |  Quiet re-sends since start: ${StratumMetrics.quietResendCount.toLong}
                |  Quiet fresh jobs since start: ${StratumMetrics.quietFreshJobCount.toLong}
                |pool_status:
                |${json(PoolJsonMethodsImplicits.pool_status.encodeJson(r))}""".stripMargin
            }
        }

  /** A `pool_*` read: `args` decoded as the method's options object, so it checks them as the RPC does. */
  private def read[Req, Res](s: McpStratum, args: Option[JValue], codec: JsonMethodDecoder[Req] & JsonEncoder[Res])(
      call: Req => IO[Either[JsonRpcError, Res]]
  ): IO[String] =
    s.running match
      case Left(why) => IO.pure(why)
      case Right(_) =>
        val params = args match
          case Some(o: JObject) => Some(JArray(List(o)))
          case _                => None
        codec.decodeJson(params) match
          case Left(e) => IO.raiseError(new McpArgumentError(clean(e.message, AnswerChars)))
          case Right(req) =>
            call(req).flatMap {
              case Right(res) =>
                IO.pure(json(codec.encodeJson(res).map {
                  case JString(text) =>
                    JString(clean(text, AnswerChars)) // a login or a worker's name is its owner's text
                  case other => other
                }))
              // -32052: stratum, or its events, are off, starting or stopping: an answer, not a failure
              case Left(e) if e.code == StratumDisabled.code => IO.pure(s"Not available: ${e.message}.")
              case Left(e) => IO.raiseError(McpToolError.of(e))
            }

  /** A pool URL as the tools show it: any `user:password@` written into it is never shown. The userinfo is everything
    * after the scheme (or from the start, where there is none) up to the last `@`: a password may hold `@` and `/`, so
    * neither ends it. A path holding `@` is cut too, which hides more, never less; stratum URLs carry no path.
    */
  def shown(url: String): String =
    val t = url.trim
    val start = t.indexOf("://") match
      case -1 => 0
      case i  => i + 3
    val at = t.lastIndexOf('@')
    if at >= start then t.substring(0, start) + t.substring(at + 1) else t

  /** `text` with each word that holds an `@` read as a URL, [[shown]]: the answers of the writes name pool URLs as
    * cgminer reports them, and they reach the caller and the node's log. Pool users (`0x...rig1`) have no `@`.
    */
  def scrubbed(text: String): String =
    "\\S*@\\S*".r.replaceAllIn(text, w => scala.util.matching.Regex.quoteReplacement(shown(w.matched)))

  /** The most characters of one caller-supplied field an answer carries. */
  val FieldChars: Int = 256

  /** The most characters of a write's answer, and of its log line. */
  val AnswerChars: Int = StratumConnection.LoggedLineChars

  /** `text` as one line of at most `max` characters, without escape sequences, control characters and characters that
    * are not drawn (`Sanitize.joined`): text from the caller, a peer, a miner or a contract cannot forge a line, drive
    * a terminal, or hide words from who reads it.
    */
  def clean(text: String, max: Int = FieldChars): String = Sanitize.joined(text, max, mark = "...")

  /** Why `e` was thrown, [[clean]]ed. */
  def reason(e: Throwable): String = clean(Option(e.getMessage).getOrElse(e.getClass.getSimpleName), AnswerChars)

  /** A write's answer: stripped before the pool URLs are looked for, so that no character splits one, then cut. */
  private def answered(text: String): String = clean(scrubbed(clean(text, 8 * AnswerChars)), AnswerChars)

  /** A pool's URL as the tools show it. `CgminerClient` keeps what the miner said, which a write compares. */
  private def poolUrl(url: String): String = clean(shown(url)).trim
  private def poolUser(user: String): String = clean(user).trim

  private def state(m: MinerRow): String = m.reachable match
    case None        => "not polled yet"
    case Some(true)  => "up"
    case Some(false) => s"down (${answered(m.error.getOrElse("no answer"))})"

  private def rate(h: Option[Long]): String = h.fold("not reported")(v => s"$v H/s")

  private def miners(s: McpStratum): IO[String] =
    s.managed match
      case Left(why) => IO.pure(why)
      case Right(managed) =>
        IO {
          val rows = StratumReader.minerRows(managed)
          val lines = rows.map { m =>
            val pool = m.activePool.fold("none active")(p =>
              s"pool ${p.index} ${poolUrl(p.url)} as ${poolUser(p.user)}${if p.ours then " (this node)" else ""}"
            )
            val point = m.point.fold("")(r => s"; point-here recorded, restore goes back to ${poolUrl(r.beforeUrl)}")
            s"  ${m.name} (${m.address}, ${if m.write then "writes allowed" else "read-only"}): ${state(m)}; " +
              s"hashrate 5m ${rate(m.hashrate)}; accepted ${m.accepted}, rejected ${m.rejected}, " +
              s"hardware errors ${m.hardwareErrors}; active $pool$point"
          }
          val writes =
            if s.minerWrites then "on" else s"off (${McpStratum.MinerWritesKey} = false)"
          val header = s"Managed miners: ${rows.size} registered, ${rows.count(_.reachable.contains(true))} up; " +
            s"MCP miner writes $writes"
          (header +: lines).mkString("\n")
        }

  private def miner(s: McpStratum, args: Option[JValue]): IO[String] =
    s.managed match
      case Left(why) => IO.pure(why)
      case Right(managed) =>
        IO {
          val name = string(args, "name")
          managed.status(name).map(StratumReader.minerRow(managed, _)) match
            case None => throw notManaged(s"no managed miner is named ${clean(name, 64)}")
            case Some(m) =>
              val pools =
                if m.pools.isEmpty then Vector("    none read")
                else
                  m.pools.map(p =>
                    s"    ${p.index}: ${poolUrl(p.url)} as ${poolUser(p.user)}, ${clean(p.status)}, priority ${p.priority}" +
                      s"${if p.active then ", ACTIVE" else ""}${if p.ours then ", this node" else ""}" +
                      s", accepted ${p.accepted}, rejected ${p.rejected}"
                  )
              val devices = m.devices.map(d =>
                s"    ${d.index}: ${clean(d.name)}, ${clean(d.status)}, " +
                  s"${d.temperature.fold("temperature not reported")(t => s"$t C")}" +
                  s", hashrate 5m ${rate(d.hashrate)}"
              )
              val point = m.point.fold("none")(r =>
                s"back to ${poolUrl(r.beforeUrl)} as ${poolUser(r.beforeUser)}; this node's pool ${shown(r.ourUrl)} as " +
                  s"${r.ourUser}" +
                  s"${if r.added then " (added by point-here)" else " (listed before point-here)"}"
              )
              (Vector(
                s"Miner ${m.name}:",
                s"  Address: ${m.address} (${m.api})",
                s"  Writes: ${if m.write then "allowed (write = true)" else "read-only (write = false)"}",
                s"  State: ${state(m)}",
                s"  Polled at: ${m.polledAt.fold("never")(_.toString)}",
                s"  Version: ${m.version.fold("not known")(clean(_))}",
                s"  Hashrate 5m: ${rate(m.hashrate)}",
                s"  Shares: accepted ${m.accepted}, rejected ${m.rejected}, stale ${m.stale}, " +
                  s"hardware errors ${m.hardwareErrors}",
                s"  Temperatures: ${if m.temperatures.isEmpty then "not reported" else m.temperatures.mkString(", ")}",
                s"  Fans: ${if m.fans.isEmpty then "not reported" else m.fans.mkString(", ")}",
                s"  Uptime: ${m.uptimeSeconds.fold("not reported")(u => s"$u s")}",
                s"  Point-here record: $point",
                "  Pools:"
              ) ++ pools ++ Option.when(devices.nonEmpty)("  Devices:").toVector ++ devices).mkString("\n")
        }

  // ---- writes -----------------------------------------------------------------------------------------------------

  private val LateSlack: FiniteDuration = 50.millis

  private def notManaged(why: String): McpToolError =
    new McpToolError(McpErrorCode.NotFound, why, Some("Call stratum_miners for the names, and use one of them."))

  /** What a write that did not succeed is, of whose outcome is known.
    *
    * @param miner
    *   the registered name, where `known`
    * @param late
    *   whether it ended at its deadline
    */
  private def refused(why: String, miner: String, known: Boolean, late: Boolean): McpToolError =
    if !known then notManaged(why)
    else if why == answered(ManagedMiners.InFlight(miner)) then
      // not to be repeated blindly: the write under way may be the caller's own, given up on
      new McpToolError(
        McpErrorCode.Busy,
        why,
        Some("Read stratum_miner once that write has ended, and decide then whether another is wanted."),
        repeat = Some(false)
      )
    else if why == answered(ManagedMiners.NotPolled(miner)) then new McpToolError(McpErrorCode.Busy, why)
    else if late then new McpToolError(McpErrorCode.Timeout, why) // and nothing was sent, or it would be unknown
    else
      new McpToolError(
        McpErrorCode.Refused,
        why,
        Some("Read stratum_miner to see what the miner does now, and tell the user why it was refused.")
      )

  private def nothingSent(why: String): Boolean = why.contains("nothing was sent") || why.contains("nothing is sent")

  private def field(args: Option[JValue], key: String): JValue = args.fold(JNothing: JValue)(_ \ key)

  private def string(args: Option[JValue], key: String): String =
    field(args, key) match
      case JString(v) if v.trim.nonEmpty => v.trim
      case JString(_)                    => throw new McpArgumentError(s"$key must be a non-empty string")
      case JNothing | JNull              => throw new McpArgumentError(s"$key is required: a string")
      case _                             => throw new McpArgumentError(s"$key must be a string")

  private def int(args: Option[JValue], key: String): Int =
    field(args, key) match
      case JInt(n) if n >= 0 && n <= Int.MaxValue => n.toInt
      case JNothing | JNull                       => throw new McpArgumentError(s"$key is required: a non-negative integer")
      case _                                      => throw new McpArgumentError(s"$key must be a non-negative integer")

  /** The pool the caller saw, as the miner's last poll lists it: its URL as cgminer reports it (the caller saw it as
    * [[shown]]) and its user. `ManagedMiners` reads `pools` again and sends nothing where it is another pool by then.
    */
  private def seen(managed: ManagedMiners, name: String, args: Option[JValue]): (String, String) =
    val url = string(args, "expect_url")
    val user = string(args, "expect_user")
    val listed = managed.status(name).toVector.flatMap(_.pools)
    // the forms stratum_miner may have shown: raw, without userinfo, or cleaned
    listed
      .find(p =>
        (p.url == url || shown(p.url) == url || poolUrl(p.url) == url) && (p.user == user || poolUser(p.user) == user)
      )
      .fold((url, user))(p => (p.url, p.user))

  /** Point-here to this node's own listener as `<coinbase>.<name>`, always: MCP takes no URL or user (B-896 S1). */
  private def pointHere(s: McpStratum, args: Option[JValue])(
      managed: ManagedMiners,
      until: Long
  ): Either[String, String] =
    val name = string(args, "name")
    managed.find(name).toRight(s"no managed miner is named $name").flatMap { m =>
      val before = seen(managed, m.name, args)
      for
        url <- managed.endpoints
          .pointUrl(m.address)
          .left
          .map(why => s"$why; nothing was sent (MCP points only at this node's own listener)")
        user <- s
          .coinbase()
          .map(c => ManagedMiners.defaultUser(c.toString, m.name))
          .toRight(
            "the node's coinbase is not chosen (fukuii.mining.coinbase is the shipped default, and miner_setEtherbase " +
              "was not called): point-here logs in as <coinbase>.<miner name>; nothing was sent"
          )
        said <- managed.pointHere(m.name, url, user, before, Some(until))
      yield said
    }

  private def numbered(args: Option[JValue], write: Int => MinerWrite)(
      managed: ManagedMiners,
      until: Long
  ): Either[String, String] =
    val name = string(args, "name")
    val n = int(args, "pool")
    managed.command(name, write(n), Some(seen(managed, name, args)), Some(until))

  /** A miner write: refused, with nothing sent, where stratum or the miners are off or the MCP opt-in is false; then
    * `run`, on a blocking thread, with a deadline [[McpStratum.WriteDeadline]] away that its lock wait and every
    * cgminer call share. Where a write fails past that deadline its outcome is not known, and the answer says so. A
    * refusal is an error answer. The answer and its log line carry no `user:password@` of a pool URL, no control
    * character, and at most [[AnswerChars]] characters.
    */
  private def write(s: McpStratum, tool: String, args: Option[JValue])(
      run: (ManagedMiners, Long) => Either[String, String]
  ): IO[String] =
    s.managed match
      case Left(why)                  => IO.raiseError(new McpToolError(McpErrorCode.NotServed, s"$why Nothing was sent."))
      case Right(_) if !s.minerWrites => IO.raiseError(new McpToolError(McpErrorCode.Refused, McpStratum.WritesOff))
      case Right(managed) =>
        IO.blocking {
          val until = System.nanoTime() + s.writeDeadline.toNanos
          val result = run(managed, until)
          // a few ms of slack: the client counts what is left of the deadline in whole milliseconds
          val late = result.isLeft && System.nanoTime() - until >= -LateSlack.toNanos
          (result, late)
        }.flatMap { (result, late) =>
          // the registered name, never the caller's text: it is written to the log
          val miner = field(args, "name") match
            case JString(n) => managed.find(n.trim).fold("(none)")(_.name)
            case _          => "(none)"
          // both sides are scrubbed: a refusal names the pools as cgminer reports them, and so does a success
          // ("restore switches back to <url>"); each then is cleaned for the log and the caller
          val answer = result.left.map(answered).map(answered)
          answer match
            case Right(said) =>
              log.info("MCP miner write: tool={} miner={} outcome=done: {}", tool, miner, said)
              IO.pure(said)
            // ManagedMiners says "outcome is not known" where a command may have reached the miner; past the deadline,
            // anything that does not say nothing was sent is unknown too
            case Left(why) if why.contains(ManagedMiners.OutcomeUnknown) || late && !nothingSent(why) =>
              log.warn("MCP miner write: tool={} miner={} outcome=unknown: {}", tool, miner, why)
              IO.raiseError(
                new McpToolError(
                  McpErrorCode.OutcomeUnknown,
                  s"outcome unknown: read stratum_miner before any retry ($why)"
                )
              )
            case Left(why) =>
              log.warn("MCP miner write: tool={} miner={} outcome=refused: {}", tool, miner, why)
              IO.raiseError(refused(why, miner, known = managed.find(miner).isDefined, late))
        }.uncancelable // a caller that is gone, or a batch out of time, must not lose the log line of a write that ran
