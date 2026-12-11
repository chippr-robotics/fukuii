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

  import com.chipprbots.ethereum.stratum.AbusePolicy
  import com.chipprbots.ethereum.stratum.BanKey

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
