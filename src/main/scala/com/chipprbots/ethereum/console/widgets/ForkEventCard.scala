package com.chipprbots.ethereum.console.widgets

import org.jline.utils.AttributedString
import org.jline.utils.AttributedStringBuilder
import org.jline.utils.AttributedStyle

import com.chipprbots.ethereum.console.*
import com.chipprbots.ethereum.console.TuiText.fitToWidth
import com.chipprbots.ethereum.console.TuiText.formatNumber
import com.chipprbots.ethereum.console.gfx.Blocks
import com.chipprbots.ethereum.console.gfx.Graphic
import com.chipprbots.ethereum.console.gfx.GraphicRegion
import com.chipprbots.ethereum.console.gfx.PixelBuffer
import com.chipprbots.ethereum.console.panels.Ctx
import com.chipprbots.ethereum.forkbanner.ForkBanner
import com.chipprbots.ethereum.forkbanner.ForkCrossing

/** A live fork crossing on screen (spec 036 US3, FR-010): a card over the body, the mascot celebrating on its left and
  * the crossing's facts on its right, in every graphics mode.
  *
  *   - pixel: the art as an image over the card's cells, its confetti moving under full motion
  *   - block: the same pixels as half-block cells
  *   - text: the log banner's ASCII mascot (spec 036 art review), so a terminal without colour or graphics still sees
  *     the event (US3 scenario 3)
  *
  * Like a dialog it replaces body rows only: the header, its head and peers, and the alert row above it keep updating
  * (FR-010). It is never the only place the crossing is told: the log has the banner, the Chain view the record.
  */
private[console] object ForkEventCard:

  /** The art's size in cells: 28 pixels across, 26 down, two to a cell. */
  val ArtCols: Int = 28
  val ArtRows: Int = 13

  /** The facts' columns the card needs, at the least: a label and half the hash, so the hash wraps in two rows. */
  val MinFactCols: Int = 43

  /** A fact's label column. */
  private val LabelCols: Int = 9

  /** The hint, in full. */
  private val HintLong: String = "Esc dismiss . [2] Chain for details"

  /** The art's colours, xterm-256 indices (spec 029 FR-014): outline, greens, eyes, headphones, mouth, confetti. */
  val Colours: Map[Char, Int] = Map(
    'K' -> 16,
    'G' -> 118,
    'g' -> 76,
    'd' -> 34,
    'W' -> 231,
    'E' -> 17,
    'e' -> 26,
    'H' -> 239,
    'h' -> 243,
    'L' -> 154,
    'M' -> 88,
    'T' -> 211,
    'Y' -> 214,
    'P' -> 201,
    'C' -> 39,
    'O' -> 202,
    'V' -> 135,
    'A' -> 214
  )

  /** The mascot celebrating, two frames that differ in the confetti only (spec 036 art review). */
  val Frames: Seq[Seq[String]] = ForkEventArt.Frames

  /** Frame `i`'s pixels. */
  def art(i: Int): PixelBuffer = PixelBuffer.of(Frames(i % Frames.size), Colours)

  private lazy val buffers: Vector[PixelBuffer] = Frames.indices.map(art).toVector

  /** The frame on screen: the confetti changes every other tick under full motion; still otherwise (FR-013's reduced
    * motion, and pause).
    */
  def frame(s: TuiState): Int =
    if s.motion == Motion.Full then ((s.forkEventFrame / 2) % Frames.size).toInt else 0

  /** `body` with the card over its middle rows, and the card's graphic region, from the body's corner; the rows the
    * card covers, so the caller drops what was pictured under them.
    */
  def over(body: Seq[AttributedString], event: ForkEvent, width: Int, c: Ctx): Drawn =
    if body.isEmpty || width < 8 then Drawn(body, Nil, 0 until 0)
    else
      val crossing = event.crossing
      val graphics = c.state.graphics
      // the art the card shows on its left, when the body has the room for it beside the facts
      val pictured = graphics != GraphicsMode.Text
      val (artCols, artRows) =
        if pictured then (ArtCols, ArtRows) else (ForkBanner.MascotCols, ForkBanner.Mascot.size)
      val room = width - 2
      val besideArt = room - artCols - 3
      val withArt = besideArt >= MinFactCols && body.size >= artRows + 2
      val factCols = if withArt then besideArt else room - 1
      // a body short of the full facts' rows gets them without their blank rows
      val full = factRows(crossing, factCols, c)
      val facts =
        if body.size >= (if withArt then artRows else 0).max(full.size) + 2 then full
        else factRows(crossing, factCols, c, compact = true)
      val inner = if withArt then artRows.max(facts.size) else facts.size
      if body.size < inner + 2 || factCols < MinFactCols then
        // too small for the card: one line names the fork and the block
        val line = row(
          1,
          width,
          Seq(
            text(
              s"${c.g.celebration.text} Fork ${ForkBanner.displayNames(crossing.forks)} activated ${c.g.dot.text} block " +
                s"${formatNumber(crossing.number.toLong)} ${c.g.dot.text} Esc",
              titleStyle(c)
            )
          )
        )
        val at = body.size / 2
        Drawn(body.updated(at, line), Nil, at until at + 1)
      else
        // the card is as wide as its widest fact, centred; a blank row above and below parts it from the panels
        val factWidth = facts.map(_.columnLength()).max
        val cols = (if withArt then artCols + 3 else 1) + factWidth + 1
        val left = ((width - cols) / 2).max(0)
        val margin = if body.size >= inner + 4 then 1 else 0
        val start = ((body.size - (inner + 2 + 2 * margin)) / 2).max(0)
        val rule = row(left, width, Seq(text(c.g.separator.text * cols, c.t.healthy)))
        val blank = new AttributedString(" " * width)
        val artCells: Seq[AttributedString] =
          if !withArt then Nil
          else
            graphics match
              case GraphicsMode.Block    => Blocks.render(buffers(frame(c.state)), ArtCols, ArtRows)
              case GraphicsMode.Pixel(_) => Seq.fill(ArtRows)(new AttributedString(" " * ArtCols))
              case GraphicsMode.Text     => ForkBanner.Mascot.map(r => text(r, c.t.healthy))
        val artTop = (inner - artCells.size) / 2
        val factTop = (inner - facts.size) / 2
        val lines = (0 until inner).map { i =>
          val fact = facts.lift(i - factTop).getOrElse(text("", c.t.value))
          if withArt then
            val cell = artCells.lift(i - artTop).getOrElse(new AttributedString(" " * artCols))
            row(left, width, Seq(text(" ", c.t.value), fitToWidth(cell, artCols), text("  ", c.t.value), fact))
          else row(left, width, Seq(text(" ", c.t.value), fact))
        }
        val edge = Seq.fill(margin)(blank)
        val drawn = edge ++ ((rule +: lines) :+ rule) ++ edge
        val region = Option.when(withArt && graphics.isInstanceOf[GraphicsMode.Pixel])(
          GraphicRegion(
            "fork-event",
            start + margin + 1 + artTop,
            left + 1,
            ArtCols,
            ArtRows,
            Graphic.Chart(s"fork-event-${frame(c.state)}", buffers(frame(c.state))),
            alt = "FORK"
          )
        )
        Drawn(body.take(start) ++ drawn ++ body.drop(start + drawn.size), region.toSeq, start until start + drawn.size)

  /** What `over` drew: the body's rows, the card's region, and the rows it covers. */
  final case class Drawn(rows: Seq[AttributedString], regions: Seq[GraphicRegion], covers: Range)

  /** The facts beside the art, each at most `cols` wide (FR-003's facts): the title and the fork's name in the card's
    * own accents, then label and value rows. Every value is whole (FR-008): the hash wraps under its label rather than
    * lose digits, and the hint drops its second half before it is cut.
    */
  private[widgets] def factRows(x: ForkCrossing, cols: Int, c: Ctx, compact: Boolean = false): Seq[AttributedString] =
    val dot = c.g.dot.text
    val cel = c.g.celebration.text
    def id(s: String) = s.takeWhile(_ != ' ')
    def field(label: String, value: String) =
      concat(text(label.padTo(LabelCols, ' '), c.t.label), text(value, c.t.value))
    // the hash on one row, or its digits in even rows under `0x`, so the halves line up: 0x + 32, then 32
    val room = (cols - LabelCols).max(10)
    val hashRows =
      if x.hash.length <= room then Seq(x.hash)
      else
        val digits = x.hash.stripPrefix("0x")
        val count = (digits.length + room - 3) / (room - 2)
        digits
          .grouped((digits.length + count - 1) / count)
          .toSeq
          .zipWithIndex
          .map((d, i) => (if i == 0 then "0x" else "  ") + d)
    val hint =
      if cols >= HintLong.length + 2 then s"Esc dismiss $dot [2] Chain for details" else "Esc dismiss"
    val rows =
      Seq(
        text(s"$cel F O R K   A C T I V A T E D $cel", titleStyle(c))
      ) ++ Option.unless(compact)(text("", c.t.value)) ++ Seq(
        text(s" ${ForkBanner.displayNames(x.forks)} ", c.t.accent),
        field("network", s"${ForkBanner.networkName(x.network, x.chainId)} $dot chain ${x.chainId}"),
        field("block", formatNumber(x.number.toLong))
      ) ++ hashRows.zipWithIndex.map((part, i) => field(if i == 0 then "hash" else "", part)) ++ Seq(
        field("time", ForkBanner.utc(x.timestamp)),
        field("fork id", s"${id(x.forkIdBefore)} ${c.g.steady.text} ${id(x.forkIdAfter)}")
      ) ++ Option.unless(compact)(text("", c.t.value)) :+ text(hint, c.t.muted)
    // each row as wide as it is, so the card fits its widest; one wider than `cols` (a long fork name) is cut
    rows.map(line => if line.columnLength() <= cols then line else TuiText.fit(line, cols, c.g, reserveLast = false))

  /** The title's style: bold in the warning hue, the one colour the dashboard keeps for what needs a look; the header's
    * reverse bar while it flashes.
    */
  private def titleStyle(c: Ctx): AttributedStyle =
    if c.state.headerFlash then c.t.accent else c.t.warn.bold()

  private def concat(parts: AttributedString*): AttributedString =
    val sb = new AttributedStringBuilder()
    parts.foreach(sb.append)
    sb.toAttributedString

  private def text(s: String, style: AttributedStyle) = new AttributedString(s, style)

  private def row(left: Int, width: Int, parts: Seq[AttributedString]): AttributedString =
    val sb = new AttributedStringBuilder()
    sb.append(" " * left)
    parts.foreach(sb.append)
    fitToWidth(sb.toAttributedString, width)
