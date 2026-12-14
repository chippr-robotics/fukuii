package com.chipprbots.ethereum.console.panels

import java.time.Duration

import org.jline.utils.AttributedString

import com.chipprbots.ethereum.console.*
import com.chipprbots.ethereum.console.TuiText.formatHashrate
import com.chipprbots.ethereum.console.TuiText.formatNumber
import com.chipprbots.ethereum.console.TuiText.formatPercent
import com.chipprbots.ethereum.console.TuiText.formatShort
import com.chipprbots.ethereum.console.panels.Rows.*

/** The Mining view (key `0`, ETC only; spec 031 S8, FR-060, `contracts/observability.md` § TUI): the stratum service as
  * the probe read it ([[StratumSample]]). By tier:
  *   - S: the listeners, the job, the shares, the top five workers;
  *   - M: and the verification, twelve workers, the found blocks and the abuse policy;
  *   - L: and the event outbox, and as many workers as fit.
  *
  * At M and up, where `managed-miners` lists any (S8c, FR-068), a Miners panel: each miner's state, hash rate, shares,
  * temperatures and fans, and its active pool, marked where it is this node. `miner <name>` opens one
  * ([[minerDetail]]).
  *
  * The workers' list takes `Up`/`Down`, and `Enter` opens a worker's detail ([[detail]]). Worker names, logins and ban
  * reasons are the miners' and the operator's text: drawn through [[TuiText.external]]. It reads the snapshot alone.
  */
private[console] object StratumPanels:

  /** The workers each tier lists; L lists as many as fit. */
  def workerRows(tier: Tier): Int = tier match
    case Tier.S => 5
    case Tier.M => 12
    case Tier.L => StratumSample.MaxWorkers

  def panels(c: Ctx): Seq[Panel] =
    c.state.snapshot.flatMap(_.local.stratum) match
      case None =>
        Seq(
          vitalsPanel(c, withSummary = true),
          Panel(1, 2, 2, (w, _) => offRows(c, w), separated = true),
          fillPanel
        )
      case Some(s) =>
        val tier = c.tier
        val m = tier != Tier.S
        Seq(vitalsPanel(c, withSummary = true)) ++
          Seq(
            Panel(1, 1 + s.listeners.size, 2, (w, _) => listeners(c, s, w), separated = true),
            Panel(1, if m then 2 else 1, 2, (w, _) => job(c, s, w), separated = true),
            Panel(1, 3, 2, (w, _) => shares(c, s, w), separated = true)
          ) ++
          Option.when(m)(Panel(1, 1, 4, (w, _) => Seq(verification(c, s, w)), separated = true)) ++
          Seq(
            Panel(
              2,
              2 + workerRows(tier).min(s.workerCount.max(1)),
              3,
              (w, n) => workers(c, s, w, n),
              separated = true,
              fill = tier == Tier.L
            )
          ) ++
          // S8c (FR-068): the managed miners, where any is registered, M and up
          Option.when(m && s.miners.nonEmpty)(
            Panel(2, 2 + s.miners.size.min(MinerRows), 4, (w, n) => minersPanel(c, s, w, n), separated = true)
          ) ++
          Option.when(m)(Panel(1, 1 + s.found.size.min(5).max(1), 4, (w, _) => found(c, s, w), separated = true)) ++
          Option.when(m)(Panel(1, 1 + s.bans.size.min(3), 5, (w, _) => abuse(c, s, w), separated = true)) ++
          Option.when(tier == Tier.L)(Panel(1, 1, 6, (w, _) => Seq(outbox(c, s, w)), separated = true)).toSeq
  // with no fill panel below S and M the last rows stay blank

  /** Stratum off on this ETC node: what turns it on. */
  private def offRows(c: Ctx, w: Int): Seq[AttributedString] =
    Seq(
      fit(field("Stratum", text("off", c.t.muted), c.t), w, c.g),
      fit(
        text("   set fukuii.mining.stratum.enabled = true and restart; miners then connect to this node", c.t.muted),
        w,
        c.g
      )
    )

  private def dot(c: Ctx): String = s" ${c.g.dot.text} "

  /** A latency as the view says it: `480 ms`, `1.2 s`; `none yet` with nothing recorded in the window. */
  def latency(d: Option[Duration]): String = d.fold("none yet") { d =>
    val ms = d.toNanos / 1_000_000.0
    if ms < 1.0 then "<1 ms"
    else if ms < 1000.0 then s"${ms.round} ms"
    else String.format(java.util.Locale.ROOT, "%.1f s", ms / 1000.0)
  }

  /** `…00000c0ffe`: the end of a login, which is how an operator tells two apart. The ellipsis leads, so no figure is
    * shown cut.
    */
  def shortLogin(login: String, g: TuiGlyphs): String =
    val clean = TuiText.external(login, g)
    if clean.length > 14 then g.ellipsis.text + clean.takeRight(10) else clean

  /** A worker's name, cut to `cols`: the miner's own text. */
  private def workerName(worker: String, cols: Int, g: TuiGlyphs): String =
    val clean = TuiText.external(worker, g)
    if clean.codePointCount(0, clean.length) > cols then
      clean.substring(0, clean.offsetByCodePoints(0, (cols - 1).max(0))) + g.ellipsis.text
    else clean

  // ---- the panels -------------------------------------------------------------------------------------------------

  private def listeners(c: Ctx, s: StratumSample, w: Int): Seq[AttributedString] =
    val head =
      Seq(
        s"${s.listeners.size} listener${if s.listeners.size == 1 then "" else "s"}",
        s"connections ${formatNumber(s.connections.toLong)}/${formatNumber(s.maxConnections.toLong)}",
        s"${formatNumber(s.sessions)} sessions"
      ).mkString(dot(c))
    val drained = if s.draining then text(s"${dot(c)}DRAINED: new connections refused", c.t.warn.bold()) else blank
    val title = fit(concat(field("Stratum", text(head, c.t.value), c.t), drained), w, c.g)
    title +: s.listeners.map { l =>
      val state = if l.up then text(s"${c.g.check.text} bound", c.t.healthy) else text("not bound", c.t.error)
      val security =
        if l.tls then text("TLS", c.t.healthy)
        else if l.plaintextPublic then text("plaintext, public (allow-plaintext-public)", c.t.warn)
        else text("plaintext, loopback", c.t.value)
      fit(
        concat(
          text(s"   ${l.address.padTo(22, ' ')} ", c.t.value),
          security,
          text(s"${dot(c)}${l.dialects.mkString(", ")}${dot(c)}", c.t.value),
          state
        ),
        w,
        c.g
      )
    }

  private def job(c: Ctx, s: StratumSample, w: Int): Seq[AttributedString] =
    val first = s.jobHeight match
      case None => text("no job yet: the first is built when the node has a head to build on", c.t.muted)
      case Some(height) =>
        val age = s.jobIssuedAt.fold("")(at => s"${dot(c)}${ago(c, at)} old")
        val clean = s.jobClean.fold("")(cl => s"${dot(c)}${if cl then "clean" else "recommit"}")
        // S has room for the p99 alone, whole
        val notify =
          if c.tier == Tier.S then s"notify p99 ${latency(s.jobLatencyP99)}"
          else s"head${c.g.arrow.text}notify p50 ${latency(s.jobLatencyP50)}, p99 ${latency(s.jobLatencyP99)}"
        text(s"height ${formatNumber(height)}$age$clean${dot(c)}$notify", c.t.value)
    val head = fit(field("Job", first, c.t), w, c.g)
    if c.tier == Tier.S then Seq(head)
    else
      val build = Seq(
        s"template p99 pool ${latency(s.buildPoolP99)}, solo ${latency(s.buildSoloP99)}",
        s"solo coinbases ${formatNumber(s.soloUsed)}/${formatNumber(s.soloMax)}"
      ).mkString(dot(c))
      Seq(head, fit(field("", text(build, c.t.value), c.t), w, c.g))

  /** The accepted submits a minute between each two points, for the chart. */
  private def acceptedRates(s: StratumSample): Seq[Option[Long]] =
    s.points
      .sliding(2)
      .collect {
        case Seq(a, b) if b.at.isAfter(a.at) =>
          val seconds = Duration.between(a.at, b.at).toMillis / 1000.0
          Some(((b.share("accepted") - a.share("accepted")).max(0L) * 60.0 / seconds).round)
      }
      .toSeq

  private def shares(c: Ctx, s: StratumSample, w: Int): Seq[AttributedString] =
    val window = StratumSample.Window
    val covered = s.covered(window).getSeconds
    val over = if covered >= window.getSeconds - 5 then "10 min" else formatShort(covered)
    val hashrate = s.hashrate.fold("pool hashrate not known yet")(h => s"pool ${formatHashrate(h)}")
    val stale = s.staleShare.fold("")(share => s"${dot(c)}stale ${formatPercent(share)}")
    val head = fit(
      field(
        "Shares",
        text(s"${formatNumber(s.acceptedPerMinute)}/min accepted${dot(c)}$hashrate$stale", c.t.value),
        c.t
      ),
      w,
      c.g
    )
    val rates = acceptedRates(s)
    val caption = s"  accepted/min over $over"
    val cols = (w - 1 - WormIndentCols - caption.length).max(0)
    val chart = fit(
      concat(
        text(s"   ${"Rate".padTo(WormLabelCols, ' ')}", c.t.label),
        text(ObservatoryPanels.spark(rates, cols, c.g), c.t.healthy),
        text(caption, c.t.muted)
      ),
      w,
      c.g
    )
    val counts = StratumSample.Outcomes.map { o =>
      val n = s.sharesIn(o, window)
      val label = o.replace("low_difficulty", "low-diff")
      s"$label ${formatNumber(n)}"
    }
    val outcomes = fit(
      concat(text(s"   ${over.padTo(WormLabelCols, ' ')}", c.t.label), text(counts.mkString(dot(c)), c.t.value)),
      w,
      c.g
    )
    Seq(head, chart, outcomes)

  private def verification(c: Ctx, s: StratumSample, w: Int): AttributedString =
    val load = s.verifyQueue.toDouble / s.verifyCapacity.max(1)
    val style = if load >= 0.5 then c.t.warn else c.t.value
    val queue = s"queue ${formatNumber(s.verifyQueue.toLong)}/${formatNumber(s.verifyCapacity.toLong)}"
    fit(
      field(
        "Verify",
        concat(
          text(s"${s.verifyMode.replace('_', '-')}${dot(c)}${s.verifyThreads} threads${dot(c)}", c.t.value),
          text(queue, style),
          text(s"${dot(c)}p99 ${latency(s.verifyP99)}", c.t.value)
        ),
        c.t
      ),
      w,
      c.g
    )

  /** The columns of the workers' table, from the left: login, worker, sessions, hashrate, accepted/stale/invalid,
    * difficulty, last share. The narrow tier leaves out the difficulty.
    */
  private def workers(c: Ctx, s: StratumSample, w: Int, n: Int): Seq[AttributedString] =
    val selected = c.state.selectedWorker
    val shown = (n - 2).max(0).min(workerRows(c.tier))
    val title = fit(
      field(
        "Workers",
        text(
          if !s.listsRead then s"being read${c.g.ellipsis.text}"
          else if s.workerCount == 0 then "none logged in"
          else s"${formatNumber(s.workerCount.toLong)} by hashrate${dot(c)}Up/Down select${dot(c)}Enter opens one",
          c.t.value
        ),
        c.t
      ),
      w,
      c.g
    )
    val wide = c.tier != Tier.S
    val columns: Seq[(Int, String)] =
      Seq(3 -> "Login", 18 -> "Worker", 31 -> "Sess", 37 -> "Hashrate", 50 -> "Acc/Stale/Inv") ++
        (if wide then Seq(67 -> "Diff", 78 -> "Last") else Seq(67 -> "Last"))
    val header = strip(w, columns.map((at, label) => at -> text(label, c.t.label)), c.g)
    // the rows shown follow the selection, as the Peers list does: it is never off screen
    val at = selected.map(key => s.workers.indexWhere(_.key == key)).filter(_ >= 0).getOrElse(0)
    val first = (at - shown + 1).max(0)
    val rows = s.workers.slice(first, first + shown).map { wk =>
      val mark = if selected.contains(wk.key) then c.t.accent else c.t.value
      val last = wk.lastShareAt.fold("never")(at => s"${ago(c, at)} ago")
      val cells = Seq(
        1 -> text(if selected.contains(wk.key) then c.g.arrow.text else " ", c.t.accent),
        3 -> text(shortLogin(wk.login, c.g), mark),
        18 -> text(workerName(wk.worker, 12, c.g), mark),
        31 -> text(wk.sessions.toString, c.t.value),
        37 -> text(formatHashrate(wk.hashrate), c.t.value),
        50 -> text(
          s"${formatNumber(wk.accepted)}/${formatNumber(wk.stale)}/${formatNumber(wk.invalid)}",
          if wk.invalid > 0 then c.t.warn else c.t.value
        )
      ) ++
        (if wide then Seq(67 -> text(TuiText.formatCount(wk.difficulty), c.t.value), 78 -> text(last, c.t.value))
         else Seq(67 -> text(last, c.t.value)))
      strip(w, cells, c.g)
    }
    title +: (if s.workers.isEmpty then Nil else header +: rows)

  private def found(c: Ctx, s: StratumSample, w: Int): Seq[AttributedString] =
    val title = fit(
      field(
        "Found",
        text(
          if !s.listsRead then s"being read${c.g.ellipsis.text}"
          else if s.found.isEmpty then "no block found yet"
          else s"${formatNumber(s.found.size.toLong)} newest first${dot(c)}pending until the first checkpoint",
          c.t.value
        ),
        c.t
      ),
      w,
      c.g
    )
    title +: s.found.take(5).map { b =>
      val style = b.status match
        case "orphaned"  => c.t.error
        case "uncle"     => c.t.warn
        case "canonical" => c.t.healthy
        case _           => c.t.value
      strip(
        w,
        Seq(
          3 -> text(formatNumber(b.height), c.t.value),
          15 -> text(shortId(b.hash, c.g), c.t.value),
          27 -> text(s"${shortLogin(b.login, c.g)}.${workerName(b.worker, 10, c.g)}", c.t.value),
          55 -> text(b.status, style),
          66 -> text(s"depth ${b.depth}", c.t.value),
          78 -> text(s"${ago(c, b.foundAt)} ago", c.t.muted)
        ),
        c.g
      )
    }

  private def abuse(c: Ctx, s: StratumSample, w: Int): Seq[AttributedString] =
    val (ip, login) = s.banCounts
    val actions = Seq("throttle", "disconnect", "ban").map(a => s"$a ${formatNumber(s.abuseActions.getOrElse(a, 0L))}")
    val title = fit(
      field(
        "Abuse",
        text(
          s"bans ip ${formatNumber(ip.toLong)}, login ${formatNumber(login.toLong)}${dot(c)}" + actions.mkString(", "),
          c.t.value
        ),
        c.t
      ),
      w,
      c.g
    )
    title +: s.bans.take(3).map { b =>
      val left = formatShort(Duration.between(c.state.now, b.until).getSeconds.max(0L))
      strip(
        w,
        Seq(
          3 -> text(TuiText.external(b.key, c.g), c.t.value),
          50 -> text(s"${if b.admin then "operator" else "policy"}, $left left", c.t.value),
          74 -> text(TuiText.external(b.reason, c.g), c.t.muted)
        ),
        c.g
      )
    }

  private def outbox(c: Ctx, s: StratumSample, w: Int): AttributedString =
    val value = s.outbox match
      case None => text("off (stratum.events.enabled = false)", c.t.muted)
      case Some(o) if o.state == "failed" =>
        text("events: writer down (no events are committed; restart the node)", c.t.error)
      case Some(o) if o.state != "open" =>
        text(o.state, c.t.warn)
      case Some(o) =>
        val held = (o.nextSeq - o.oldestSeq).max(0L)
        val used =
          if o.retentionCount > 0 then s" (${formatPercent(held.toDouble / o.retentionCount)} of retention)" else ""
        text(
          Seq(
            s"seq ${formatNumber(o.oldestSeq)} to ${formatNumber(o.nextSeq)}$used",
            s"commit p99 ${latency(o.commitP99)}",
            s"${formatNumber(o.subscribers)} subscriber${if o.subscribers == 1 then "" else "s"}",
            s"gaps ${formatNumber(o.gaps)}",
            s"lagging ${formatNumber(o.lagging)}",
            s"dropped ${formatNumber(o.dropped)}"
          ).mkString(dot(c)),
          c.t.value
        )
    fit(field("Events", value, c.t), w, c.g)

  // ---- the worker detail ------------------------------------------------------------------------------------------

  /** One worker, opened with Enter from the workers' list: its figures, its sessions open, its last ten minutes as a
    * chart, and its found blocks.
    */
  def detail(c: Ctx, key: String): Seq[Panel] =
    Seq(
      vitalsPanel(c, withSummary = true),
      Panel(2, 24, 2, (w, n) => detailRows(c, key, w, n), separated = true),
      fillPanel
    )

  private def detailRows(c: Ctx, key: String, w: Int, n: Int): Seq[AttributedString] =
    val sample = c.state.snapshot.flatMap(_.local.stratum)
    val title = fit(text(" Worker   Esc returns to the list", c.t.healthy.bold()), w, c.g)
    val worker = sample.flatMap(_.workers.find(_.key == key))
    val (login, name) = key.split("/", 2) match
      case Array(l, n) => (l, n)
      case _           => (key, "")
    val ident = Seq(
      fit(field("Login", text(TuiText.external(login, c.g), c.t.value), c.t), w, c.g),
      fit(field("Worker", text(TuiText.external(name, c.g), c.t.value), c.t), w, c.g)
    )
    worker match
      case None =>
        val state =
          if !sample.exists(_.listsRead) then text(s"being read${c.g.ellipsis.text}", c.t.muted)
          else text("no longer listed", c.t.warn)
        (title +: ident) :+ fit(field("State", state, c.t), w, c.g)
      case Some(wk) =>
        val figures = Seq(
          "Rate" -> s"${formatHashrate(wk.hashrate)} (10 min estimate)",
          "Shares" -> s"accepted ${formatNumber(wk.accepted)}${dot(c)}stale ${formatNumber(wk.stale)}${dot(c)}invalid ${formatNumber(wk.invalid)}",
          "Diff" -> TuiText.formatCount(wk.difficulty),
          "Last" -> wk.lastShareAt.fold("no share yet")(at => s"${ago(c, at)} ago")
        ).map((l, v) => fit(field(l, text(v, c.t.value), c.t), w, c.g))
        val minutes = sample.flatMap(_.workerMinutes).filter(_._1 == key).map(_._2).getOrElse(Vector.empty)
        val chart =
          val values = minutes.map(d => Some((d / 60).min(BigInt(Long.MaxValue)).toLong))
          val caption = if minutes.isEmpty then "  being read" else "  hashrate a minute, 10 min"
          val cols = (w - 1 - WormIndentCols - caption.length).max(0)
          fit(
            concat(
              text(s"   ${"Chart".padTo(WormLabelCols, ' ')}", c.t.label),
              text(ObservatoryPanels.spark(values, cols, c.g), c.t.healthy),
              text(caption, c.t.muted)
            ),
            w,
            c.g
          )
        val sessions =
          sample.toSeq.flatMap(_.sessionsOpen).filter(sess => sess.login.contains(login) && sess.worker.contains(name))
        val sessionRows =
          fit(
            field("Open", text(s"${sessions.size} session${if sessions.size == 1 then "" else "s"}", c.t.value), c.t),
            w,
            c.g
          ) +: sessions.map { sess =>
            strip(
              w,
              Seq(
                3 -> text(sess.id.take(12), c.t.value),
                17 -> text(sess.dialect.getOrElse("?"), c.t.value),
                27 -> text(TuiText.external(sess.remote, c.g), c.t.value),
                50 -> text(s"for ${ago(c, sess.openedAt)}", c.t.value),
                63 -> text(s"diff ${TuiText.formatCount(sess.difficulty)}", c.t.value)
              ),
              c.g
            )
          }
        val blocks = sample.toSeq.flatMap(_.found).filter(b => b.login == login && b.worker == name)
        val foundRows =
          fit(
            field("Found", text(s"${blocks.size} block${if blocks.size == 1 then "" else "s"}", c.t.value), c.t),
            w,
            c.g
          ) +: blocks.map { b =>
            strip(
              w,
              Seq(
                3 -> text(formatNumber(b.height), c.t.value),
                15 -> text(shortId(b.hash, c.g), c.t.value),
                27 -> text(b.status, c.t.value),
                40 -> text(s"${ago(c, b.foundAt)} ago", c.t.muted)
              ),
              c.g
            )
          }
        ((title +: ident) ++ figures ++ Seq(chart) ++ sessionRows ++ foundRows).take(n)

  // ---- the managed miners (S8c, FR-068) ---------------------------------------------------------------------------

  /** The most miners the panel lists; `miner <name>` opens any. */
  val MinerRows: Int = 8

  /** A miner's state: up, down, or not yet polled. */
  private def minerState(c: Ctx, m: MinerRow): AttributedString = m.reachable match
    case Some(true)  => text(s"${c.g.check.text} up", c.t.healthy)
    case Some(false) => text("down", c.t.error)
    case None        => text(s"polling${c.g.ellipsis.text}", c.t.muted)

  /** `61-70C`, the hottest and coolest reported; `n/r` where none is. */
  private def temps(m: MinerRow): String =
    if m.temperatures.isEmpty then "n/r"
    else
      val lo = m.temperatures.min.round
      val hi = m.temperatures.max.round
      if lo == hi then s"${hi}C" else s"$lo-${hi}C"

  private def fanText(m: MinerRow): String =
    if m.fans.isEmpty then "n/r" else s"${m.fans.max}rpm"

  /** The miner's own text, cut to `cols` from the left: the ellipsis leads, so the end (a port, a worker) is kept and
    * no figure is shown cut.
    */
  private def tail(text: String, cols: Int, g: TuiGlyphs): String =
    val clean = TuiText.external(text, g)
    val n = clean.codePointCount(0, clean.length)
    if n <= cols then clean
    else g.ellipsis.text + clean.substring(clean.offsetByCodePoints(0, n - (cols - g.ellipsis.text.length).max(0)))

  /** A pool URL as a row shows it: its `host:port`, the miner's own text, cut to `cols`. */
  private def poolPlace(url: String, cols: Int, g: TuiGlyphs): String =
    // the scheme is dropped, and any `user:password@` written into the URL is never shown
    tail(url.trim.replaceFirst("^[A-Za-z0-9+.-]+://", "").replaceFirst("^[^/@]*@", ""), cols, g)

  private def minersPanel(c: Ctx, s: StratumSample, w: Int, n: Int): Seq[AttributedString] =
    val up = s.miners.count(_.reachable.contains(true))
    val title = fit(
      field(
        "Miners",
        text(
          s"${s.miners.size} registered${dot(c)}$up up${dot(c)}miner <name> opens one${dot(c)}n/r: not reported",
          c.t.value
        ),
        c.t
      ),
      w,
      c.g
    )
    val header = strip(
      w,
      Seq(3 -> "Name", 15 -> "State", 26 -> "Hashrate 5m", 39 -> "Acc/Rej/HW", 55 -> "Temp", 63 -> "Fan", 71 -> "Pool")
        .map((at, label) => at -> text(label, c.t.label)),
      c.g
    )
    val rows = s.miners.take((n - 2).max(0).min(MinerRows)).map { m =>
      val pool = m.activePool match
        case None => text(if m.pools.isEmpty then "no pool" else "no active pool", c.t.muted)
        case Some(p) =>
          concat(
            text(poolPlace(p.url, 17, c.g), c.t.value),
            if p.ours then text(s" ${c.g.check.text} this node", c.t.healthy) else blank
          )
      strip(
        w,
        Seq(
          3 -> text(workerName(m.name, 11, c.g), c.t.value),
          15 -> minerState(c, m),
          26 -> text(m.hashrate.fold("-")(formatHashrate), c.t.value),
          39 -> text(
            s"${formatNumber(m.accepted)}/${formatNumber(m.rejected)}/${formatNumber(m.hardwareErrors)}",
            if m.hardwareErrors > 0 then c.t.warn else c.t.value
          ),
          55 -> text(temps(m), c.t.value),
          63 -> text(fanText(m), c.t.value),
          71 -> pool
        ),
        c.g
      )
    }
    title +: header +: rows

  /** One managed miner, opened with `miner <name>`: what it is, its state, its pools with which is active and which is
    * this node, its devices, and what `point-here` recorded.
    */
  def minerDetail(c: Ctx, name: String): Seq[Panel] =
    Seq(
      vitalsPanel(c, withSummary = true),
      Panel(2, 30, 2, (w, n) => minerDetailRows(c, name, w, n), separated = true),
      fillPanel
    )

  private def minerDetailRows(c: Ctx, name: String, w: Int, n: Int): Seq[AttributedString] =
    val title = fit(text(" Miner   Esc returns to the view", c.t.healthy.bold()), w, c.g)
    val miner = c.state.snapshot.flatMap(_.local.stratum).flatMap(_.miners.find(_.name == name))
    def row(label: String, value: AttributedString): AttributedString = fit(field(label, value, c.t), w, c.g)
    miner match
      case None =>
        Seq(
          title,
          row("Name", text(TuiText.external(name, c.g), c.t.value)),
          row("State", text("not listed", c.t.warn))
        )
      case Some(m) =>
        val ident = row(
          "Name",
          text(
            s"${TuiText.external(m.name, c.g)}${dot(c)}${m.address}${dot(c)}" +
              m.version.fold(m.api)(v => TuiText.external(v, c.g)),
            c.t.value
          )
        )
        val access = row(
          "Access",
          if m.write then text("writes allowed (write = true): the miner actions may change it", c.t.warn)
          else text("read-only (write = false)", c.t.value)
        )
        val polled = m.polledAt.fold("")(at => s"${dot(c)}polled ${ago(c, at)} ago")
        val state = row(
          "State",
          m.reachable match
            case None => text(s"not polled yet${c.g.ellipsis.text}", c.t.muted)
            case Some(true) =>
              concat(
                text(s"${c.g.check.text} answers$polled", c.t.healthy),
                m.error.fold(blank)(e => text(s"${dot(c)}${TuiText.external(e, c.g)}", c.t.warn))
              )
            case Some(false) =>
              val since = m.changedAt.fold("")(at => s" for ${ago(c, at)}")
              text(s"not reachable$since$polled: ${TuiText.external(m.error.getOrElse("?"), c.g)}", c.t.error)
        )
        val figures = Seq(
          "Uptime" -> m.uptimeSeconds.fold("not reported")(formatShort),
          "Rate" -> m.hashrate.fold("not reported")(h => s"${formatHashrate(h)} (5 min, as it reports it)"),
          "Shares" -> (s"accepted ${formatNumber(m.accepted)}${dot(c)}rejected ${formatNumber(m.rejected)}${dot(c)}" +
            s"stale ${formatNumber(m.stale)}${dot(c)}hardware errors ${formatNumber(m.hardwareErrors)}"),
          "Temps" -> (if m.temperatures.isEmpty then "not reported"
                      else m.temperatures.map(t => s"${t.round}C").mkString(", ")),
          "Fans" -> (if m.fans.isEmpty then "not reported" else m.fans.map(f => s"$f rpm").mkString(", "))
        ).map((l, v) => row(l, text(v, c.t.value)))
        val point = m.point.map(r =>
          row(
            "Here",
            text(
              s"point-here recorded: restore goes back to ${poolPlace(r.beforeUrl, 28, c.g)}",
              c.t.accent
            )
          )
        )
        val poolsHead = row(
          "Pools",
          text(
            if m.pools.isEmpty then "none listed"
            else s"${m.pools.size}${dot(c)}${c.g.arrow.text} the one it works for",
            c.t.value
          )
        )
        val poolRows = m.pools.map { p =>
          strip(
            w,
            Seq(
              1 -> text(if p.active then c.g.arrow.text else " ", c.t.accent),
              3 -> text(p.index.toString, c.t.value),
              7 -> text(poolPlace(p.url, 30, c.g), if p.active then c.t.accent else c.t.value),
              39 -> text(tail(p.user, 26, c.g), c.t.value),
              67 -> text(
                workerName(p.status, 8, c.g),
                if p.status.equalsIgnoreCase("Alive") then c.t.healthy else c.t.warn
              ),
              77 -> text(s"prio ${p.priority}", c.t.value),
              86 -> (if p.ours then text(s"${c.g.check.text} this node", c.t.healthy) else blank)
            ),
            c.g
          )
        }
        val devHead =
          row("Devices", text(if m.devices.isEmpty then "none listed" else m.devices.size.toString, c.t.value))
        val devRows = m.devices.map { d =>
          strip(
            w,
            Seq(
              3 -> text(d.index.toString, c.t.value),
              7 -> text(workerName(d.name, 16, c.g), c.t.value),
              25 -> text(workerName(d.status, 10, c.g), c.t.value),
              37 -> text(d.temperature.fold("temp not reported")(t => s"${t.round}C"), c.t.value),
              57 -> text(d.hashrate.fold("-")(formatHashrate), c.t.value)
            ),
            c.g
          )
        }
        ((Seq(title, ident, access, state) ++ figures ++ point.toSeq :+ poolsHead) ++ poolRows ++ (devHead +: devRows))
          .take(n)
