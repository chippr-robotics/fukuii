package com.chipprbots.ethereum.console.panels

import org.jline.utils.AttributedString
import org.jline.utils.AttributedStringBuilder
import org.jline.utils.AttributedStyle

import com.chipprbots.ethereum.console.*
import com.chipprbots.ethereum.console.TuiText.formatHashrate
import com.chipprbots.ethereum.console.TuiText.formatNumber
import com.chipprbots.ethereum.console.TuiText.formatShort
import com.chipprbots.ethereum.console.panels.Rows.*

/** The mining panel of the Overview, on an ETC node (spec 027 FR-023, research §3.4): whether mining is on, its
  * coinbase, hashrate, blocks mined, stale shares and `eth_getWork` count, and the DAG with its epoch and progress.
  *
  * With the internal miner off it is one row: `Mining off`, or, when external miners are asking this node for work or
  * have submitted a hashrate, `Mining off (internal) · external: 48.2 MH/s · getWork 1,204 (20/min)`. With mining on,
  * tier S has one row (the hashrate and the DAG) and from tier M there are two: the coinbase and the DAG, then the
  * hashrate and the counts.
  *
  * It exists only where the probe read the mining metrics (`LocalSample.mining`), which `StdNode` does on an ETC node:
  * an ETH node has no mining panel. It reads the snapshot alone, as every panel does, and it has nothing of a fee
  * market, a treasury or a base fee: ETC Fork 1 (spec 032) is scheduled on no shipped chain, and pins the base fee to
  * 0.
  *
  * The DAG's epoch is the ECIP-1099 epoch (a block's number over 60,000 after Thanos), not the 30,000-block number
  * older tools name. A DAG that is being built shows its percent and a spinner, which is the one thing here that moves
  * (`TuiRenderer.mayMove`); under reduced motion or pause the spinner is the glyph set's still dot.
  */
private[console] object MiningPanel:

  /** The panel, if the probe read the mining metrics; with stratum on, one more row for it (spec 031 S8). */
  def panel(c: Ctx): Option[Panel] =
    c.state.snapshot.flatMap(_.local.mining).map { m =>
      val rowCount = if !c.state.nodeSettings.miningEnabled || c.tier == Tier.S then 1 else 2
      val stratum = c.state.snapshot.flatMap(_.local.stratum)
      Panel(
        1,
        rowCount + stratum.size,
        4,
        (w, n) => (rows(c, m, w) ++ stratum.map(stratumRow(c, _, w))).take(n.max(1)),
        separated = true
      )
    }

  /** The stratum service in one row (spec 031 S8): sessions, the pool's hashrate, accepted shares a minute, the stale
    * share over ten minutes, and the last block found. The Mining view (`0`) has the rest.
    */
  def stratumRow(c: Ctx, s: StratumSample, w: Int): AttributedString =
    val dot = s" ${c.g.dot.text} "
    val last = s.lastFound.fold("no block found")(b =>
      s"found ${formatNumber(b.height)} ${formatShort(java.time.Duration.between(b.foundAt, c.state.now).getSeconds.max(0L))} ago"
    )
    // S has room for the first three, whole: a figure is never cut
    val values = (Seq(
      s"${formatNumber(s.sessions)} sessions",
      s.hashrate.fold("pool hashrate not known yet")(h => s"pool ${formatHashrate(h)}"),
      s"${formatNumber(s.acceptedPerMinute)} shares/min"
    ) ++ Option
      .when(c.tier != Tier.S)(
        Seq(
          s.staleShare.fold("stale none judged")(f => s"stale ${TuiText.formatPercent(f)}"),
          last
        )
      )
      .toSeq
      .flatten).mkString(dot)
    val state = if s.draining then text(s"DRAINED$dot", c.t.warn.bold()) else blank
    fit(concat(text(s"   ${"Stratum".padTo(WormLabelCols, ' ')}", c.t.label), state, text(values, c.t.value)), w, c.g)

  /** The mining monitor of the RPC view (spec 029 FR-041): the panel's rows, then the hashrate and the work requests
    * over the readings kept (ten minutes of them, once the dashboard has run that long), with the figure now and the
    * highest of them. A node that was never asked for work and reports no hashrate has no history to draw, and the
    * monitor is the panel alone.
    */
  def monitor(c: Ctx): Option[Panel] =
    c.state.snapshot.flatMap(_.local.mining).map { m =>
      val base = if !c.state.nodeSettings.miningEnabled || c.tier == Tier.S then 1 else 2
      val charted = m.history.exists(p => p.hashrate > 0 || p.getWorkPerMinute.exists(_ > 0))
      Panel(
        base,
        base + (if charted then 2 else 0),
        3,
        (w, n) => (rows(c, m, w) ++ history(c, m, w)).take(n),
        separated = true
      )
    }

  /** The fewest glyphs a chart is drawn with. */
  private val MinChartCols: Int = 8

  /** The two charts. Each spans every reading kept, however few glyphs there is room for (a glyph is the highest of the
    * readings it stands for), against the highest of them all: the figure the caption gives. The caption says how long
    * the readings span, which is under ten minutes until the dashboard has run that long. A reading that was not known
    * is a gap, and is not said to be nothing.
    */
  private def history(c: Ctx, m: MiningSample, w: Int): Seq[AttributedString] =
    val span = for
      first <- m.history.headOption
      last <- m.history.lastOption
    yield java.time.Duration.between(first.at, last.at).getSeconds.max(0L)
    val over = span.filter(_ > 0).fold("")(s => s" in ${formatShort(s)}")
    def chart(label: String, values: Seq[Option[Long]], say: Long => String): AttributedString =
      val now = s"  now ${values.lastOption.flatten.fold(c.g.missing.text)(say)}"
      val highest = values.flatten.maxOption.fold("")(peak => s" ${c.g.dot.text} highest ${say(peak)}$over")
      val room = w - 1 - (3 + WormLabelCols)
      // The caption is said whole or in part, never cut: the highest goes first where the row is too narrow for it.
      val caption = if room - (now + highest).length >= MinChartCols then now + highest else now
      val cols = (room - caption.length).max(0)
      val row = concat(
        text(s"   ${label.padTo(WormLabelCols, ' ')}", c.t.label),
        text(ObservatoryPanels.spark(values, cols, c.g), c.t.healthy),
        text(caption, c.t.value)
      )
      fit(row, w, c.g)
    Seq(
      // "Rate", not "Hashrate": the panel's own row above is named that.
      chart("Rate", m.history.map(p => Some(p.hashrate)), h => if h > 0 then formatHashrate(h) else "none"),
      chart("Work", m.history.map(_.getWorkPerMinute), n => s"${formatNumber(n)}/min")
    )

  /** The panel's rows, each fitted to `w`. */
  def rows(c: Ctx, m: MiningSample, w: Int): Seq[AttributedString] =
    if !c.state.nodeSettings.miningEnabled then Seq(fit(offRow(c, m), w, c.g))
    else
      val dot = s" ${c.g.dot.text} "
      val hashrate = if m.hashrate > 0 then formatHashrate(m.hashrate) else "none reported"
      val first = new AttributedStringBuilder()
      // Enabled at the start, and no longer running: stopped from here, or it failed. Either way it starts again
      // only with the node, and the row says so in place of "on".
      if c.state.minerStopped.contains(true) then
        first.append(field("Mining", text("STOPPED until the node restarts", c.t.warn.bold()), c.t))
      else first.append(field("Mining", text("on", c.t.healthy.bold()), c.t))
      if c.tier == Tier.S then first.append(dot + hashrate, c.t.value)
      else m.coinbase.foreach(a => first.append(s"${dot}coinbase ${ClPanel.shortHex(a, c.g, head = 8)}", c.t.value))
      first.append(dot, c.t.value)
      val (piece, style) = dag(c, m.dag)
      first.append(piece, style)
      val head = fit(first.toAttributedString, w, c.g)
      if c.tier == Tier.S then Seq(head)
      else
        val mined = s"blocks mined ${formatNumber(m.blocksMined)}" +
          m.lastMinedAt.fold("")(at =>
            s" (last ${formatShort(java.time.Duration.between(at, c.state.now).getSeconds)} ago)"
          )
        val getWork =
          s"getWork ${formatNumber(m.getWork)}" + m.getWorkPerMinute.fold("")(r => s" (${formatNumber(r)}/min)")
        val values = Seq(hashrate, mined, s"stale ${formatNumber(m.staleShares)}", getWork).mkString(dot)
        val detail = concat(text(s"   ${"Hashrate".padTo(WormLabelCols, ' ')}", c.t.label), text(values, c.t.value))
        Seq(head, fit(detail, w, c.g))

  /** The row of a node whose internal miner is off. `mining-enabled` gates the internal CPU miner only: `eth_getWork`
    * and `eth_submitHashrate` still serve ethminer and pools, and a node that is being asked for work says so, with the
    * hashrate they last submitted and the getWork count, instead of "off" while the count climbs. The reader is not
    * gated on `mining-enabled` for this: the gauges are read whatever the miner is doing.
    */
  private def offRow(c: Ctx, m: MiningSample): AttributedString =
    if m.getWork <= 0 && m.hashrate <= 0 then field("Mining", text("off", c.t.muted), c.t)
    else
      val dot = s" ${c.g.dot.text} "
      val hashrate = if m.hashrate > 0 then formatHashrate(m.hashrate) else "none reported"
      val getWork =
        Option.when(m.getWork > 0)(
          s"getWork ${formatNumber(m.getWork)}" + m.getWorkPerMinute.fold("")(r => s" (${formatNumber(r)}/min)")
        )
      concat(
        field("Mining", text("off (internal)", c.t.muted), c.t),
        text(dot + (Seq(s"external: $hashrate") ++ getWork).mkString(dot), c.t.value)
      )

  /** The DAG as the row says it, and the style it is drawn in. */
  private def dag(c: Ctx, sample: Option[DagSample]): (String, AttributedStyle) =
    val spinner = WormBar.spinner(c.state.tick, c.state.motion, c.g)
    sample match
      case None                => ("DAG not started", c.t.muted)
      case Some(d) if d.loaded => (s"DAG epoch ${d.epoch} ${c.g.check.text} loaded", c.t.healthy)
      case Some(d) =>
        d.phase match
          case DagPhase.Pending    => (s"DAG epoch ${d.epoch} preparing $spinner", c.t.warn)
          case DagPhase.Loading    => (s"DAG epoch ${d.epoch} loading ${d.progress}% $spinner", c.t.warn)
          case DagPhase.Generating => (s"DAG epoch ${d.epoch} generating ${d.progress}% $spinner", c.t.warn)
