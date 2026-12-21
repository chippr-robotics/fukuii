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
import com.chipprbots.ethereum.forkbanner.ForkEmblem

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
      val room = width - 2
      val mascot = mascotPicture(c)
      val emblem = ForkEmblem.of(crossing.forks).map(emblemPicture(_, c))
      // the pictures beside the facts: the mascot and the fork's emblem when both fit; else the emblem alone, which
      // says which fork; else the mascot; else none
      val choices = Seq(mascot +: emblem.toSeq, emblem.toSeq, Seq(mascot)).distinct.filter(_.nonEmpty) :+ Nil
      def factRoom(pictures: Seq[Picture]) =
        room - 1 - pictures.map(_.cols + 2).sum - (if pictures.size > 1 then 1 else 0)
      val pictures = choices
        .find(p => factRoom(p) >= MinFactCols && p.forall(_.rows + 2 <= body.size))
        .getOrElse(Nil)
      // beside two pictures the facts keep to their narrowest, the hash in two rows, so the emblem stays by them
      val factCols = if pictures.size > 1 then MinFactCols else factRoom(pictures)
      // a body short of the full facts' rows gets them without their blank rows
      val full = factRows(crossing, factCols, c)
      val tallest = pictures.map(_.rows).maxOption.getOrElse(0)
      val facts =
        if body.size >= tallest.max(full.size) + 2 then full else factRows(crossing, factCols, c, compact = true)
      val inner = tallest.max(facts.size)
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
        // the columns, left to right: the mascot, the facts as wide as the widest, the emblem; each centred down
        val factWidth = facts.map(_.columnLength()).max
        val factColumn = Picture(facts.map(fitToWidth(_, factWidth)), factWidth, facts.size, None)
        // a picture alone on the left, where the mascot goes; with two, the mascot left and the emblem right
        val columns = pictures.take(1) ++ Seq(factColumn) ++ pictures.drop(1)
        // the gap before each column: two, and three before an emblem on the right, apart from the facts' longest row
        val gaps = columns.indices.map(i => if i == 0 then 0 else if i == 2 then 3 else 2)
        val cols = 1 + columns.map(_.cols).sum + gaps.sum + 1
        val left = ((width - cols) / 2).max(0)
        val margin = if body.size >= inner + 4 then 1 else 0
        val start = ((body.size - (inner + 2 + 2 * margin)) / 2).max(0)
        val rule = row(left, width, Seq(text(c.g.separator.text * cols, c.t.healthy)))
        val blank = new AttributedString(" " * width)
        val lines = (0 until inner).map { i =>
          val cells = columns.map { col =>
            val top = (inner - col.rows) / 2
            fitToWidth(col.cells.lift(i - top).getOrElse(new AttributedString("")), col.cols)
          }
          row(
            left,
            width,
            text(" ", c.t.value) +: cells.zip(gaps).flatMap((cell, g) => Seq(text(" " * g, c.t.value), cell))
          )
        }
        val edge = Seq.fill(margin)(blank)
        val drawn = edge ++ ((rule +: lines) :+ rule) ++ edge
        // each picture drawn as an image in pixel mode, over the blank cells the column left for it
        val offsets = columns
          .zip(gaps)
          .scanLeft((left + 1, 0)) { case ((at, _), (col, g)) => (at + g + col.cols, at + g) }
          .tail
          .map(_._2)
        val regions = columns.zip(offsets).flatMap { (col, at) =>
          col.image.map { (id, picture, buffer, alt) =>
            GraphicRegion(
              id,
              start + margin + 1 + (inner - col.rows) / 2,
              at,
              col.cols,
              col.rows,
              Graphic.Chart(picture, buffer),
              alt
            )
          }
        }
        Drawn(body.take(start) ++ drawn ++ body.drop(start + drawn.size), regions, Range(start, start + drawn.size))

  /** One column of the card: its rows, its size in cells, and in pixel mode the image over it (region id, picture id,
    * pixels, alt).
    */
  final private case class Picture(
      cells: Seq[AttributedString],
      cols: Int,
      rows: Int,
      image: Option[(String, String, PixelBuffer, String)]
  )

  /** The mascot celebrating: an image in pixel mode, half blocks in block mode, the log banner's ASCII in text mode. */
  private def mascotPicture(c: Ctx): Picture =
    val f = frame(c.state)
    c.state.graphics match
      case GraphicsMode.Text =>
        Picture(ForkBanner.Mascot.map(text(_, c.t.healthy)), ForkBanner.MascotCols, ForkBanner.Mascot.size, None)
      case GraphicsMode.Block => Picture(Blocks.render(buffers(f), ArtCols, ArtRows), ArtCols, ArtRows, None)
      case GraphicsMode.Pixel(_) =>
        Picture(
          Seq.fill(ArtRows)(new AttributedString("")),
          ArtCols,
          ArtRows,
          Some(("fork-event", s"fork-event-$f", buffers(f), "FORK"))
        )

  /** The fork's emblem, still, in the mascot's three modes. */
  private def emblemPicture(e: ForkEmblem, c: Ctx): Picture =
    val cols = ForkEmblem.Size
    val rows = ForkEmblem.Size / 2
    c.state.graphics match
      case GraphicsMode.Text  => Picture(e.ascii.map(text(_, c.t.value)), ForkEmblem.AsciiCols, e.ascii.size, None)
      case GraphicsMode.Block => Picture(Blocks.render(emblemBuffer(e), cols, rows), cols, rows, None)
      case GraphicsMode.Pixel(_) =>
        val alt = e.animal.split(' ').last.toUpperCase(java.util.Locale.ROOT)
        Picture(
          Seq.fill(rows)(new AttributedString("")),
          cols,
          rows,
          Some(("fork-emblem", s"fork-emblem-${alt.toLowerCase(java.util.Locale.ROOT)}", emblemBuffer(e), alt))
        )

  private val emblemBuffers = scala.collection.concurrent.TrieMap.empty[ForkEmblem, PixelBuffer]

  /** `e`'s pixels, read once. */
  def emblemBuffer(e: ForkEmblem): PixelBuffer =
    emblemBuffers.getOrElseUpdate(e, PixelBuffer.of(e.pixels, ForkEmblem.Colours))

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
