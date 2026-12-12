package com.chipprbots.ethereum.jsonrpc.mcp

import cats.effect.IO

import org.json4s.JsonAST.*
import org.json4s.JsonDSL.*
import org.json4s.jvalue2monadic
import org.json4s.native.JsonMethods.pretty
import org.json4s.native.JsonMethods.render
import org.slf4j.LoggerFactory

import com.chipprbots.ethereum.console.MinerRow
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
  */
final case class McpStratum(
    pool: Option[StratumPool] = None,
    miners: Option[ManagedMiners] = None,
    refusal: Option[String] = None,
    coinbase: () => Option[Address] = () => None,
    minerWrites: Boolean = false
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

  val Off: McpStratum = McpStratum()

  /** The opt-in of the miner write tools. */
  val MinerWritesKey: String = "fukuii.network.rpc.mcp.miner-writes"

  val NotEnabled: String = "Stratum is not enabled"

  val EnableHint: String =
    "set fukuii.mining.stratum.enabled = true and restart (ETC and Mordor proof-of-work only)"

  val NoMiners: String =
    "No managed miners are configured: list them in fukuii.mining.stratum.managed-miners (stratum must be enabled) " +
      "and restart."

  val WritesOff: String =
    s"MCP miner writes are off ($MinerWritesKey = false): nothing was sent. Set it to true and restart to allow them; " +
      "each miner also needs write = true in fukuii.mining.stratum.managed-miners."

/** A tool's refusal or failure: `tools/call` answers it with `isError: true` and this message. */
final class McpToolError(message: String) extends Exception(message)

/** The stratum tools (B-896). The reads answer what the `pool` RPC answers, through [[PoolService]] and its encoders,
  * and what the TUI's Miners panel shows, through [[StratumReader.minerRow]]. The writes call the functions the TUI's
  * `miner` action calls ([[ManagedMiners]]), each sent once, on a blocking thread.
  */
object McpStratumTools:

  private val log = LoggerFactory.getLogger("com.chipprbots.ethereum.jsonrpc.mcp.McpStratumTools")

  private val readOnly = Some(McpToolAnnotations(readOnlyHint = Some(true)))
  private val readOnlyIdempotent = Some(McpToolAnnotations(readOnlyHint = Some(true), idempotentHint = Some(true)))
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
        "Point a managed miner at this node's stratum: adds this node's pool unless listed, switches to it, and " +
          "records the pool it worked for so stratum_miner_restore can switch back. expect_url and expect_user are " +
          "its active pool as stratum_miner showed it." + writeNote
      ),
      inputSchema = Some(
        schema(
          List("name", "expect_url", "expect_user"),
          nameProp,
          expectUrlProp,
          expectUserProp,
          "url" -> prop("string", "This node's stratum URL to add (default: the node's plaintext ethproxy listener)"),
          "user" -> prop("string", "The login to use, <0x address>.<worker> (default: <coinbase>.<miner name>)")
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

  /** Runs tool `name`, one of [[names]]; any other name is answered `Unknown tool`. */
  def execute(name: String, args: Option[JValue], deps: McpDependencies): IO[String] =
    val s = deps.stratum
    name match
      case Status      => status(s)
      case Workers     => read(s, args, PoolJsonMethodsImplicits.pool_workers)(s.service.workers)
      case FoundBlocks => read(s, args, PoolJsonMethodsImplicits.pool_foundBlocks)(s.service.foundBlocks)
      case Bans        => read(s, args, PoolJsonMethodsImplicits.pool_bans)(s.service.bans)
      case Miners      => miners(s)
      case Miner       => miner(s, args)
      case PointHere   => write(s, name, args)(pointHere(s, args))
      case Restore     => write(s, name, args)(m => m.restore(string(args, "name")))
      case Restart     => write(s, name, args)(m => m.command(string(args, "name"), MinerWrite.Restart))
      case EnablePool  => write(s, name, args)(numbered(args, MinerWrite.EnablePool(_)))
      case DisablePool => write(s, name, args)(numbered(args, MinerWrite.DisablePool(_)))
      case other       => IO.pure(s"Unknown tool: $other")

  // ---- reads ------------------------------------------------------------------------------------------------------

  private def json(v: JValue): String = pretty(render(v))

  private def status(s: McpStratum): IO[String] =
    s.running match
      case Left(why) => IO.pure(why)
      case Right(pool) =>
        s.service.status(PoolStatusRequest()).flatMap {
          case Left(e) => IO.raiseError(new McpToolError(e.message))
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
          case Left(e) => IO.raiseError(new McpToolError(e.message))
          case Right(req) =>
            call(req).flatMap {
              case Right(res) => IO.pure(json(codec.encodeJson(res)))
              // -32052: stratum, or its events, are off, starting or stopping: an answer, not a failure
              case Left(e) if e.code == StratumDisabled.code => IO.pure(s"Not available: ${e.message}.")
              case Left(e)                                   => IO.raiseError(new McpToolError(e.message))
            }

  /** A pool URL as the tools show it: any `user:password@` written into it is never shown. */
  def shown(url: String): String = url.trim.replaceFirst("^([A-Za-z0-9+.-]+://)?[^/@]*@", "$1")

  /** `text` with the `user:password@` of every URL in it dropped: the answers of the writes name pool URLs as cgminer
    * reports them, and they reach the caller and the node's log.
    */
  def scrubbed(text: String): String = text.replaceAll("([A-Za-z0-9+.-]+://)[^/@\\s]*@", "$1")

  private def state(m: MinerRow): String = m.reachable match
    case None        => "not polled yet"
    case Some(true)  => "up"
    case Some(false) => s"down (${m.error.getOrElse("no answer")})"

  private def rate(h: Option[Long]): String = h.fold("not reported")(v => s"$v H/s")

  private def miners(s: McpStratum): IO[String] =
    s.managed match
      case Left(why) => IO.pure(why)
      case Right(managed) =>
        IO {
          val rows = StratumReader.minerRows(managed)
          val lines = rows.map { m =>
            val pool = m.activePool.fold("none active")(p =>
              s"pool ${p.index} ${shown(p.url)} as ${p.user}${if p.ours then " (this node)" else ""}"
            )
            val point = m.point.fold("")(r => s"; point-here recorded, restore goes back to ${shown(r.beforeUrl)}")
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
            case None => throw new McpToolError(s"no managed miner is named $name")
            case Some(m) =>
              val pools =
                if m.pools.isEmpty then Vector("    none read")
                else
                  m.pools.map(p =>
                    s"    ${p.index}: ${shown(p.url)} as ${p.user}, ${p.status}, priority ${p.priority}" +
                      s"${if p.active then ", ACTIVE" else ""}${if p.ours then ", this node" else ""}" +
                      s", accepted ${p.accepted}, rejected ${p.rejected}"
                  )
              val devices = m.devices.map(d =>
                s"    ${d.index}: ${d.name}, ${d.status}, ${d.temperature.fold("temperature not reported")(t => s"$t C")}" +
                  s", hashrate 5m ${rate(d.hashrate)}"
              )
              val point = m.point.fold("none")(r =>
                s"back to ${shown(r.beforeUrl)} as ${r.beforeUser}; this node's pool ${shown(r.ourUrl)} as ${r.ourUser}" +
                  s"${if r.added then " (added by point-here)" else " (listed before point-here)"}"
              )
              (Vector(
                s"Miner ${m.name}:",
                s"  Address: ${m.address} (${m.api})",
                s"  Writes: ${if m.write then "allowed (write = true)" else "read-only (write = false)"}",
                s"  State: ${state(m)}",
                s"  Polled at: ${m.polledAt.fold("never")(_.toString)}",
                s"  Version: ${m.version.getOrElse("not known")}",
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

  private def string(args: Option[JValue], key: String): String =
    args.map(_ \ key) match
      case Some(JString(v)) if v.trim.nonEmpty => v.trim
      case _                                   => throw new McpToolError(s"$key is required")

  private def optString(args: Option[JValue], key: String): Option[String] =
    args.map(_ \ key).collect { case JString(v) if v.trim.nonEmpty => v.trim }

  private def int(args: Option[JValue], key: String): Int =
    args.map(_ \ key) match
      case Some(JInt(n)) if n >= 0 && n <= Int.MaxValue => n.toInt
      case _                                            => throw new McpToolError(s"$key is required: a pool's number")

  /** The pool the caller saw, as the miner's last poll lists it: its URL as cgminer reports it (the caller saw it as
    * [[shown]]) and its user. `ManagedMiners` reads `pools` again and sends nothing where it is another pool by then.
    */
  private def seen(managed: ManagedMiners, name: String, args: Option[JValue]): (String, String) =
    val url = string(args, "expect_url")
    val user = string(args, "expect_user")
    val listed = managed.status(name).toVector.flatMap(_.pools)
    listed.find(p => (p.url == url || shown(p.url) == url) && p.user == user).fold((url, user))(p => (p.url, p.user))

  private def pointHere(s: McpStratum, args: Option[JValue])(managed: ManagedMiners): Either[String, String] =
    val name = string(args, "name")
    managed.find(name).toRight(s"no managed miner is named $name").flatMap { m =>
      val before = seen(managed, m.name, args)
      for
        url <- optString(args, "url").fold(managed.endpoints.pointUrl(m.address))(Right(_))
        user <- optString(args, "user").fold(
          s.coinbase()
            .map(c => ManagedMiners.defaultUser(c.toString, m.name))
            .toRight(
              "the node's coinbase is not chosen (fukuii.mining.coinbase is the shipped default): give user, " +
                "<0x address>.<worker>; nothing was sent"
            )
        )(Right(_))
        said <- managed.pointHere(m.name, url, user, before)
      yield said
    }

  private def numbered(args: Option[JValue], write: Int => MinerWrite)(managed: ManagedMiners): Either[String, String] =
    val name = string(args, "name")
    val n = int(args, "pool")
    managed.command(name, write(n), Some(seen(managed, name, args)))

  /** A miner write: refused, with nothing sent, where stratum or the miners are off or the MCP opt-in is false; then
    * `run`, on a blocking thread (its cgminer calls have the client's own timeouts). A refusal is an error answer. The
    * answer, and its log line, never carry a `user:password@` written into a pool's URL.
    */
  private def write(s: McpStratum, tool: String, args: Option[JValue])(
      run: ManagedMiners => Either[String, String]
  ): IO[String] =
    s.managed match
      case Left(why)                  => IO.raiseError(new McpToolError(s"$why Nothing was sent."))
      case Right(_) if !s.minerWrites => IO.raiseError(new McpToolError(McpStratum.WritesOff))
      case Right(managed) =>
        IO.blocking(run(managed)).flatMap { result =>
          // the registered name, never the caller's text: it is written to the log
          val miner = optString(args, "name").flatMap(managed.find).fold("(none)")(_.name)
          result.left.map(scrubbed).map(scrubbed) match
            case Right(said) =>
              log.info("MCP miner write: tool={} miner={} outcome=done: {}", tool, miner, said)
              IO.pure(said)
            case Left(why) =>
              log.warn("MCP miner write: tool={} miner={} outcome=refused: {}", tool, miner, why)
              IO.raiseError(new McpToolError(why))
        }
