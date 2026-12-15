package com.chipprbots.ethereum.console.ops

/** The stratum actions of the Ops view (spec 031 S8, FR-063, `contracts/observability.md` § Ops actions): ban, unban,
  * kick, drain and resume. Each runs the function its admin method runs (`admin_stratumBan`, `admin_stratumUnban`,
  * `admin_stratumKick`, `admin_stratumDrain`, `admin_stratumResume`), in process, so it takes effect as the RPC would.
  *
  * Every one is a Disrupt: a ban, a kick and a drain close or refuse miners' connections, and an unban and a resume let
  * back what the operator had kept out; each asks for `y` over its preview, and is written to the action log.
  *
  * On a node that is not ETC, or whose stratum is off, none is offered: the node builds no handler, and says why.
  */
object StratumActions:

  import com.chipprbots.ethereum.console.MinerPoolRow
  import com.chipprbots.ethereum.console.MinerRow
  import com.chipprbots.ethereum.stratum.AbusePolicy
  import com.chipprbots.ethereum.stratum.BanKey
  import com.chipprbots.ethereum.stratum.miners.ManagedMiners
  import com.chipprbots.ethereum.stratum.miners.MinerWrite

  /** A session open, as the previews name it. */
  final case class Session(
      id: String,
      login: Option[String],
      worker: Option[String],
      remote: String,
      ip: java.net.InetAddress
  )

  /** What the actions need of the node.
    *
    * @param ban
    *   what `admin_stratumBan` runs: a key, its seconds, its reason
    * @param unban
    *   what `admin_stratumUnban` runs: whether the key was banned
    * @param kick
    *   what `admin_stratumKick` runs: whether the session was open
    */
  final case class Node(
      sessions: () => Seq[Session],
      bans: () => Seq[(String, Long)],
      draining: () => Boolean,
      connections: () => Int,
      ban: (String, Long, String) => Either[String, Unit],
      unban: String => Either[String, Boolean],
      kick: String => Either[String, Boolean],
      drain: () => Either[String, Boolean],
      resume: () => Either[String, Boolean]
  )

  /** What the `miner` action needs of the node (spec 031 FR-068): the managed miners as their poll last found them, and
    * the functions of the node's [[com.chipprbots.ethereum.stratum.miners.ManagedMiners]], each sending what it says
    * once.
    *
    * @param miner
    *   a miner by name, as its last poll found it
    * @param pointUrl
    *   the URL of this node's stratum that `point-here` adds for a miner, or why there is none
    * @param defaultUser
    *   the user `point-here` gives a miner where none is typed: the node's coinbase and the miner's name
    *   (`contracts/stratum.md`: `<address>.<worker>`), or why there is none
    */
  final case class Miners(
      miner: String => Option[MinerRow],
      pointUrl: String => Either[String, String],
      defaultUser: String => Either[String, String],
      write: (String, MinerWrite, Option[(String, String)]) => Either[String, String],
      pointHere: (String, String, String, (String, String)) => Either[String, String],
      restore: String => Either[String, String],
      forget: String => Either[String, String]
  )

  /** The parameters a `miner` request carries of what the operator saw when typing it: the URL and user of the pool a
    * numbered write names, and the pool `point-here` will record. The run sends nothing where the miner's pools say
    * otherwise by then.
    */
  val ExpectUrl: String = "expect-url"
  val ExpectUser: String = "expect-user"

  /** `request` with what the miner's pools showed when it was typed ([[ExpectUrl]], [[ExpectUser]]): the pool a
    * numbered write names, or for `point-here` the pool it works for now. Unchanged where the miner or pool is not
    * shown.
    */
  def pinMiner(request: ActionRequest, miners: Vector[MinerRow]): ActionRequest =
    val shown = for
      m <- miners.find(r => request.param("name").exists(_.equalsIgnoreCase(r.name)))
      p <- request.param("verb") match
        case Some("switchpool" | "enablepool" | "disablepool" | "removepool") =>
          request.param("pool").flatMap(_.toIntOption).flatMap(n => m.pools.find(_.index == n))
        case Some("point-here") => beforePool(m)
        case _                  => None
    yield p
    shown.fold(request)(p =>
      request.copy(params =
        request.params.filterNot((k, _) => k == ExpectUrl || k == ExpectUser) ++
          Vector(ExpectUrl -> p.url, ExpectUser -> p.user)
      )
    )

  /** The pool `point-here` records to go back to: the one it works for, else its first by priority. */
  private def beforePool(m: MinerRow): Option[MinerPoolRow] =
    m.activePool.orElse(m.pools.sortBy(p => (p.priority, p.index)).headOption)

  /** The key the operator registers miners under. */
  val MinersKey: String = "fukuii.mining.stratum.managed-miners"

  val NoMiners: String = s"no managed miner is registered ($MinersKey)"

  val NotEtc: String = "stratum runs on ETC proof-of-work chains only"

  val StratumOff: String =
    "stratum is off on this node: set fukuii.mining.stratum.enabled = true and restart"

  /** The reason a ban from the dashboard is logged with. */
  val Reason: String = "operator (tui)"

  /** The fewest hex digits of a session id the prompt takes. */
  val MinSessionDigits: Int = 6

  private def refused(why: String): Preview = Preview(Vector.empty, Some(why))

  /** A ban's length as the operator types it: `90s`, `30m`, `12h`, `7d`, or seconds; within 1 s and 30 days. */
  def seconds(text: String): Option[Long] =
    val Typed = """^(\d{1,7})([smhd]?)$""".r
    text.trim.toLowerCase(java.util.Locale.ROOT) match
      case Typed(n, unit) =>
        val s = n.toLong * (unit match
          case "m" => 60L
          case "h" => 3600L
          case "d" => 86400L
          case _   => 1L
        )
        Option.when(s >= 1 && s <= MaxBanSeconds)(s)
      case _ => None

  /** `admin_stratumBan`'s longest ban. */
  val MaxBanSeconds: Long = 30L * 24 * 3600

  /** `ip:<literal>` or `login:<0x address>` from what was typed: either form, or the bare IP literal or address. None
    * where it is neither.
    */
  def key(typed: String): Option[String] =
    val t = typed.trim
    val lower = t.toLowerCase(java.util.Locale.ROOT)
    // Read as admin_stratumBan reads it (`BanKey.parse`), and written as `pool_bans` writes it, so the preview finds
    // the ban the node holds.
    val forms =
      if lower.startsWith("ip:") then Seq("ip:" + t.drop(3))
      else if lower.startsWith("login:") then Seq("login:" + t.drop(6))
      else Seq(s"login:$t", s"ip:$t")
    forms.iterator.map(BanKey.parse).collectFirst { case Right(k) => k.toString }

  private def duration(s: Long): String = com.chipprbots.ethereum.console.TuiText.formatShort(s)

  /** The one open session whose id starts with `typed`; Left says why there is none. */
  private def session(node: Node, typed: String): Either[String, Session] =
    val prefix = typed.trim.toLowerCase(java.util.Locale.ROOT)
    if prefix.length < MinSessionDigits || !prefix.forall(ch => Character.digit(ch, 16) >= 0) then
      Left(s"a session is named by at least $MinSessionDigits hex digits of its id")
    else
      node.sessions().filter(_.id.startsWith(prefix)) match
        case Seq(one) => Right(one)
        case Seq()    => Left(s"no session open has an id starting $prefix")
        case several  => Left(s"${several.size} sessions' ids start $prefix: type more of it")

  /** A session as a preview names it. The worker name is the miner's own text: it is not cleaned here, because the
    * dialog draws every preview line through `TuiText.external` (`widgets/DialogBox`), as it does every action's.
    */
  private def named(s: Session): String =
    val who = (s.login, s.worker) match
      case (Some(l), Some(w)) => s"$l.$w"
      case (Some(l), None)    => l
      case _                  => "not logged in"
    s"${s.id.take(12)} ($who, from ${s.remote})"

  def handlers(node: Node): Map[String, ActionHandler] = Map(
    Actions.StratumBan.name -> ActionHandler(
      request =>
        (request.param("key").flatMap(key), request.param("seconds").flatMap(seconds)) match
          case (None, _)          => refused("a ban key is ip:<address> or login:<0x and 40 hex digits>")
          case (_, None)          => refused(s"a ban lasts from 1 s to ${duration(MaxBanSeconds)}: 90s, 30m, 12h, 7d")
          case (Some(k), Some(s)) =>
            // as the policy matches a ban: a login by its address, an address by its subject (an IPv6 one's /64)
            val parsed = BanKey.parse(k).toOption
            val covered = node
              .sessions()
              .count(sess =>
                parsed match
                  case Some(BanKey.Login(login)) =>
                    sess.login.exists(l => BanKey.parse(s"login:$l").contains(BanKey.Login(login)))
                  case Some(BanKey.Ip(ip)) => AbusePolicy.subject(sess.ip) == AbusePolicy.subject(ip)
                  case None                => false
              )
            val already = node.bans().find(_._1 == k)
            Preview(
              Vector(
                s"Bans $k for ${duration(s)}, as admin_stratumBan does: until it ends or the node restarts.",
                if k.startsWith("login:") then "Its sessions are closed, and a login with it is refused (error 24)."
                else "Its connections are closed, and new ones from it are refused.",
                "The ban applies to a whitelisted address too: it is the operator's."
              ) ++ already.map(_ => s"$k is banned already: this ban replaces that one."),
              figures = Vector(s"$covered session${if covered == 1 then "" else "s"} open would close")
            )
      ,
      (request, _) =>
        (request.param("key").flatMap(key), request.param("seconds").flatMap(seconds)) match
          case (Some(k), Some(s)) => node.ban(k, s, Reason).map(_ => s"$k banned for ${duration(s)}")
          case _                  => Left("the key or the length is not one admin_stratumBan takes")
    ),
    Actions.StratumUnban.name -> ActionHandler(
      request =>
        request.param("key").flatMap(key) match
          case None => refused("a ban key is ip:<address> or login:<0x and 40 hex digits>")
          case Some(k) =>
            if !node.bans().exists(_._1 == k) then refused(s"$k is not banned")
            else Preview(Vector(s"Lifts the ban of $k, as admin_stratumUnban does: it may connect and log in again."))
      ,
      (request, _) =>
        request.param("key").flatMap(key) match
          case None => Left("the key is not one admin_stratumUnban takes")
          case Some(k) =>
            node.unban(k).flatMap(was => if was then Right(s"$k unbanned") else Left(s"$k was not banned"))
    ),
    Actions.StratumKick.name -> ActionHandler(
      request =>
        session(node, request.param("session").getOrElse("")) match
          case Left(why) => refused(why)
          case Right(s) =>
            Preview(
              Vector(
                s"Closes session ${named(s)}, as admin_stratumKick does.",
                "Its replies already queued are written first; its session.closed event says abuse.",
                "The miner may connect again at once: a ban keeps it out."
              )
            )
      ,
      (request, _) =>
        session(node, request.param("session").getOrElse("")).flatMap(s =>
          node
            .kick(s.id)
            .flatMap(open => if open then Right(s"session ${s.id.take(12)} closed") else Left("it closed already"))
        )
    ),
    Actions.StratumDrain.name -> ActionHandler(
      _ =>
        if node.draining() then refused("stratum is drained already: stratum resume accepts connections again")
        else
          Preview(
            Vector(
              "Refuses new stratum connections, as admin_stratumDrain does, until stratum resume.",
              "The sessions open keep their work and their jobs: they end when their miners leave.",
              "For a planned restart behind a failover pair: miners that reconnect go to the other node.",
              "Held in memory: a restart accepts connections again."
            ),
            figures = Vector(s"${node.connections()} connections open")
          )
      ,
      (_, _) =>
        node
          .drain()
          .map(changed =>
            if changed then "stratum drained: new connections are refused" else "stratum was drained already"
          )
    ),
    Actions.StratumResume.name -> ActionHandler(
      _ =>
        if !node.draining() then refused("stratum is not drained: it accepts connections")
        else Preview(Vector("Accepts new stratum connections again, as admin_stratumResume does.")),
      (_, _) =>
        node
          .resume()
          .map(changed =>
            if changed then "stratum resumed: new connections are accepted" else "stratum was not drained"
          )
    )
  )

  // ---- the managed miners (spec 031 FR-068) --------------------------------------------------------------------------

  /** What `miner <name> <verb>` will do, read from the miner's last poll; or why it cannot. */
  private def minerPlan(node: Miners, request: ActionRequest): Either[String, (MinerRow, Vector[String], MinerJob)] =
    val name = request.param("name").getOrElse("")
    val verb = request.param("verb").getOrElse("")
    def pool(m: MinerRow): Either[String, MinerPoolRow] =
      request.param("pool").flatMap(_.toIntOption) match
        case None => Left(s"$verb takes a pool's number")
        case Some(n) =>
          m.pools
            .find(_.index == n)
            .toRight(
              if m.pools.isEmpty then s"${m.name} lists no pool"
              else s"${m.name} lists no pool $n: its pools are ${m.pools.map(_.index).mkString(", ")}"
            )
    def named(p: MinerPoolRow): String = s"pool ${p.index} (${p.url} as ${p.user}, ${p.status})"
    val expected = for url <- request.param(ExpectUrl); user <- request.param(ExpectUser) yield (url, user)
    // the pool the operator saw when typing it, still where it was: else nothing is sent
    def confirmed(m: MinerRow, p: MinerPoolRow, what: String): Either[String, (String, String)] =
      expected match
        case None => Left(s"${m.name}'s $what was not shown when this was typed: nothing is sent; type it again")
        case Some((url, user)) if p.url == url && p.user == user => Right((url, user))
        case Some((url, _)) =>
          Left(
            s"${m.name}'s $what is now ${p.url} as ${p.user}, not $url as it was when this was typed: nothing is " +
              "sent; type it again"
          )
    // restore forget sends the miner nothing: a miner that stopped answering, or a read-only one, can still have its
    // record dropped
    val sends = !(verb == "restore" && request.param("forget").isDefined)
    for
      m <- node.miner(name).toRight(s"no managed miner is named $name ($MinersKey)")
      _ <- Either.cond(!sends || m.write, (), ManagedMiners.ReadOnly(m.name))
      _ <-
        if !sends then Right(())
        else
          m.reachable match
            case Some(true) => Right(())
            case None       => Left(ManagedMiners.NotPolled(m.name))
            case Some(false) =>
              Left(s"${m.name} did not answer its last poll (${m.error.getOrElse("no answer")}): nothing is sent to it")
      plan <- verb match
        case "addpool" =>
          (request.param("url"), request.param("user"), request.param("pass")) match
            case (Some(url), Some(user), Some(pass)) =>
              Right(
                (
                  Vector(
                    s"Adds $url as $user (password ${ActionRequest.Masked}) to ${m.name}'s pools, as cgminer's addpool does.",
                    "It is added last; the miner keeps working for its active pool until switchpool.",
                    "The miner holds it until it restarts: nothing here saves its configuration."
                  ),
                  MinerJob.Write(MinerWrite.AddPool(url, user, pass))
                )
              )
            case _ => Left("addpool takes a url, a user and a password")
        case "switchpool" =>
          pool(m).flatMap(p => confirmed(m, p, s"pool ${p.index}").map(p -> _)).flatMap { (p, e) =>
            if p.active then Left(s"${m.name} works for pool ${p.index} already")
            else
              Right(
                (
                  Vector(
                    s"Switches ${m.name} to ${named(p)}" + m.activePool.fold(".")(a =>
                      s", from pool ${a.index} (${a.url})."
                    ),
                    "Its hash rate moves to that pool at once; shares in flight to the other may be lost."
                  ) ++ Option.when(!p.status.equalsIgnoreCase("Alive"))(s"Pool ${p.index} is ${p.status} now."),
                  MinerJob.Write(MinerWrite.SwitchPool(p.index), Some(e))
                )
              )
          }
        case "enablepool" =>
          pool(m)
            .flatMap(p => confirmed(m, p, s"pool ${p.index}").map(p -> _))
            .map((p, e) =>
              (
                Vector(s"Enables ${named(p)} on ${m.name}: it may be used again."),
                MinerJob.Write(MinerWrite.EnablePool(p.index), Some(e))
              )
            )
        case "disablepool" =>
          pool(m)
            .flatMap(p => confirmed(m, p, s"pool ${p.index}").map(p -> _))
            .map((p, e) =>
              (
                Vector(s"Disables ${named(p)} on ${m.name}: it is not used until enablepool.") ++
                  Option.when(p.active)("It is the pool it works for: the miner moves to another."),
                MinerJob.Write(MinerWrite.DisablePool(p.index), Some(e))
              )
            )
        case "removepool" =>
          pool(m).flatMap(p => confirmed(m, p, s"pool ${p.index}").map(p -> _)).flatMap { (p, e) =>
            if p.active then Left(s"pool ${p.index} is the one ${m.name} works for: switchpool to another first")
            else
              Right(
                (
                  Vector(s"Removes ${named(p)} from ${m.name}'s pools.", "The pools after it are numbered one lower."),
                  MinerJob.Write(MinerWrite.RemovePool(p.index), Some(e))
                )
              )
          }
        case "restart" =>
          Right(
            (
              Vector(
                s"Restarts ${m.name}'s miner software: it stops hashing until it is back, about a minute.",
                "It comes back with its saved configuration: a pool added here and not saved is gone."
              ),
              MinerJob.Write(MinerWrite.Restart)
            )
          )
        case "point-here" =>
          for
            _ <- m.point.map(r => s"point-here is recorded already (back to ${r.beforeUrl}): restore first").toLeft(())
            url <- request.param("url").fold(node.pointUrl(m.name))(Right(_))
            user <- request.param("user").fold(node.defaultUser(m.name))(Right(_))
            before <- beforePool(m)
              .toRight(s"${m.name} lists no pool: there would be nothing for restore to switch back to")
            _ <- Either.cond(!before.ours, (), s"${m.name} works for this node already (pool ${before.index})")
            pinned <- confirmed(m, before, "active pool")
          yield (
            Vector(
              s"Adds this node's stratum, $url as $user, to ${m.name} and switches to it.",
              s"Records the pool it works for now, ${before.url} as ${before.user}: miner ${m.name} restore switches " +
                "back to it and removes this node's pool.",
              "The record is written before the switch, and held in memory: a node restart forgets it. Nothing on " +
                "the miner is saved."
            ),
            MinerJob.PointHere(url, user, pinned)
          )
        case "restore" if request.param("forget").isDefined =>
          m.point
            .toRight(s"no point-here is recorded for ${m.name}: there is nothing to forget")
            .map(r =>
              (
                Vector(
                  s"Drops the point-here record of ${m.name} (back to ${r.beforeUrl} as ${r.beforeUser}).",
                  "Nothing is sent to the miner: it keeps the pools it has, this node's included."
                ),
                MinerJob.Forget
              )
            )
        case "restore" =>
          m.point
            .toRight(s"no point-here is recorded for ${m.name}: there is nothing to restore")
            .map(r =>
              (
                Vector(
                  s"Switches ${m.name} back to ${r.beforeUrl} as ${r.beforeUser}, the pool it worked for before " +
                    "point-here,",
                  if r.added then
                    s"then removes this node's pool, ${r.ourUrl} as ${r.ourUser}, once it works for the other."
                  else s"and leaves this node's pool, ${r.ourUrl}, in its list: it was there before point-here."
                ),
                MinerJob.Restore
              )
            )
        case other => Left(s"no miner command '$other'")
    yield (m, plan._1, plan._2)

  def minerHandler(node: Miners): ActionHandler = ActionHandler(
    request =>
      minerPlan(node, request) match
        case Left(why) => refused(why)
        case Right((m, lines, _)) =>
          Preview(
            lines,
            figures = Vector(
              s"${m.pools.size} pool${if m.pools.size == 1 then "" else "s"}" +
                m.activePool.fold(", none active")(a => s", working for pool ${a.index}")
            )
          )
    ,
    (request, _) =>
      minerPlan(node, request).flatMap { (m, _, job) =>
        job match
          case MinerJob.Write(w, pool)               => node.write(m.name, w, pool)
          case MinerJob.PointHere(url, user, before) => node.pointHere(m.name, url, user, before)
          case MinerJob.Restore                      => node.restore(m.name)
          case MinerJob.Forget                       => node.forget(m.name)
      }
  )

  /** What a `miner` action runs, once its preview's checks pass. */
  private enum MinerJob:
    /** `pool`: the URL and user of the pool a numbered write names, as the operator saw it when typing it. */
    case Write(write: MinerWrite, pool: Option[(String, String)] = None)

    /** `before`: the pool it works for, as the operator saw it, that the record keeps. */
    case PointHere(url: String, user: String, before: (String, String))
    case Restore
    case Forget
