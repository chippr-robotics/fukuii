package com.chipprbots.ethereum.forkbanner

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

import scala.util.Try

import com.chipprbots.ethereum.forkid.ForkId

/** The fork banner's text (spec 036 FR-003, FR-007): fukuii's mascot beside the fork's name in large letters, then the
  * facts that tie the moment to the chain.
  *
  * The log line is a one-line summary, then the box from column 0 of the next line, so a log prefix never shifts it.
  * ASCII only, no control sequences, every box row exactly [[Width]] columns. Nothing is ever cut: a name too wide for
  * large letters beside the mascot wraps at a space, then falls back to a spaced caption, then to no art; a fact too
  * long for its row wraps under its value. Rendering never throws.
  *
  * Drawn actor/critic (spec 036 plan, art review): three rounds against an independent critic, scored on mascot
  * likeness, lettering, composition, facts, robustness and shareability.
  */
object ForkBanner:

  /** The widest row, border included. */
  val Width: Int = 80

  private val Inner: Int = Width - 2
  private val LabelCols: Int = 10

  /** The fukuii alien celebrating: antennae through the headband, headphone cups, big eyes, the open grin, confetti.
    * Original fukuii art (spec 027's mascot); every row [[MascotCols]] wide.
    */
  val Mascot: Seq[String] = Seq(
    "+   O           O   *",
    "     \\         /     ",
    "   .--\\-------/--.   ",
    "  /               \\  ",
    "[#]|  .-.   .-.  |[#]",
    "[#]| ( @ ) ( @ ) |[#]",
    "[#]|  '-'   '-'  |[#]",
    "    \\ \\'-------'/ /  ",
    " *   '.\\_______/.'  +"
  )

  val MascotCols: Int = 21

  /** The row of the grin's top: a word no taller than the mascot sits on it. */
  private val GrinRow: Int = 7

  val Title: String = "=====  *  .  +   F O R K   A C T I V A T E D   +  .  *  ====="

  /** The fork as it is named: an Ethereum upgrade by its combined name (the execution-layer half, `Amsterdam`, is the
    * schedule's key). ETC's forks, Wasp and Stinger, are named as the schedule names them.
    */
  val DisplayNames: Map[String, String] = Map("Amsterdam" -> "Glamsterdam", "Bogota" -> "Hegotá")

  /** The public networks by chain id, as people name them. */
  val NetworkNames: Map[BigInt, String] = Map(
    BigInt(1) -> "Ethereum",
    BigInt(61) -> "Ethereum Classic",
    BigInt(63) -> "Mordor",
    BigInt(11155111L) -> "Sepolia",
    BigInt(560048) -> "Hoodi",
    BigInt(17000) -> "Holesky",
    BigInt(7091047534L) -> "Plataberget",
    BigInt(655271796) -> "wasp-devnet-0"
  )

  private val Abbreviations: Map[String, String] = Map("etc" -> "Ethereum Classic", "eth" -> "Ethereum")

  /** The fork names for the log, in ASCII: `Glamsterdam`, `Hegota`, `Osaka + BPO1`. */
  def forkNames(forks: Seq[String]): String = ascii(displayNames(forks))

  /** The fork names as the TUI shows them, accents kept: `Hegotá`. */
  def displayNames(forks: Seq[String]): String = forks.map(n => DisplayNames.getOrElse(n, n)).mkString(" + ")

  /** `s` in printable ASCII (FR-007): accents dropped (`Hegotá` is `Hegota`), anything else `?`; a name from a
    * configuration can hold anything.
    */
  def ascii(s: String): String =
    java.text.Normalizer
      .normalize(s, java.text.Normalizer.Form.NFD)
      .replaceAll("\\p{M}", "")
      .map(ch => if ch >= ' ' && ch <= '~' then ch else '?')

  /** The network as people name it, with the configured name where that says something else: `Sepolia`, `Ethereum
    * Classic`, `Mordor (my-mordor)`, `devnet-7`.
    */
  def networkName(network: String, chainId: BigInt): String = ascii(knownNetworkName(network, chainId))

  private def knownNetworkName(network: String, chainId: BigInt): String =
    NetworkNames.get(chainId) match
      case None => network
      case Some(known) =>
        val lower = network.toLowerCase(java.util.Locale.ROOT)
        val mainnet = lower == "mainnet" && (chainId == BigInt(1) || chainId == BigInt(61))
        if lower == known.toLowerCase(java.util.Locale.ROOT) || Abbreviations.get(lower).contains(known) || mainnet then
          known
        else s"$known ($network)"

  /** The line before the box: what a grep for the logger finds. */
  def summary(c: ForkCrossing): String =
    s"Fork ${forkNames(c.forks)} activated: ${networkName(c.network, c.chainId)}, chain ${c.chainId}, block ${c.number}"

  /** The banner as logged: the summary, then the box on the lines after it. */
  def message(c: ForkCrossing, version: String): String = (summary(c) +: box(c, version)).mkString("\n")

  /** The box: each row exactly [[Width]] columns. */
  def box(c: ForkCrossing, version: String): Seq[String] =
    val factRows = facts(c, version).map(" " + _)
    val title = centre(Title, Inner)
    val name = forkNames(c.forks)
    val art = ForkEmblem.of(c.forks).fold(artRows(name))(emblemRows(name, _))
    val withArt = Seq(title, "") ++ art ++ Seq("") ++ factRows
    val rows =
      if withArt.forall(_.length <= Inner) then withArt
      else Seq(title, "") ++ factRows.map(_.take(Inner)) // unreachable by construction; never thrown on
    val rule = "+" + "-" * Inner + "+"
    rule +: rows.map(r => "|" + r.padTo(Inner, ' ') + "|") :+ rule

  /** The facts, labelled, one a row, a long value wrapped under itself (FR-003, FR-008). */
  def facts(c: ForkCrossing, version: String): Seq[String] =
    Seq(
      "network" -> s"${networkName(c.network, c.chainId)} (chain id ${c.chainId})",
      "fork" -> forkNames(c.forks),
      "block" -> c.number.toString,
      "hash" -> c.hash,
      "timestamp" -> s"${utc(c.timestamp)}  (unix ${java.lang.Long.toUnsignedString(c.timestamp)})",
      "fork id" -> s"${c.forkIdBefore}  ->  ${c.forkIdAfter}",
      "client" -> s"fukuii $version"
    ).flatMap((label, value) => wrap(label, value, Inner - 1))

  /** A fork id as EIP-2124 states it: `0xfc64ec04 (next 1150000)`, `next 0` when no fork is next. */
  def forkId(id: ForkId): String = f"0x${id.hash.toLong}%08x (next ${id.next.getOrElse(BigInt(0))})"

  /** `2026-12-11 13:20:00 UTC`; a timestamp no date can show (above 2^63) as its number. */
  def utc(seconds: Long): String =
    Try(
      DateTimeFormatter
        .ofPattern("uuuu-MM-dd HH:mm:ss 'UTC'")
        .withZone(ZoneOffset.UTC)
        .format(Instant.ofEpochSecond(seconds))
    )
      .filter(_ => seconds >= 0)
      .getOrElse(java.lang.Long.toUnsignedString(seconds))

  /** The mascot and the name in large letters: beside it, wrapped, centred, at the widest gap that fits; else a spaced
    * caption by its eyes; else the mascot alone.
    */
  private[forkbanner] def artRows(name: String): Seq[String] =
    val blank = " " * MascotCols
    def place(word: Seq[String], gap: Int, mascotTop: Int, wordTop: Int): Seq[String] =
      val cols = word.map(_.length).maxOption.getOrElse(0)
      val left = ((Inner - (MascotCols + gap + cols)) / 2).max(1)
      val height = (mascotTop + Mascot.size).max(wordTop + word.size)
      (0 until height).map { i =>
        val m = Mascot.lift(i - mascotTop).getOrElse(blank)
        val w = word.lift(i - wordTop).getOrElse("")
        (" " * left + m + " " * gap + w).stripTrailing()
      }
    val large = Seq(3, 2, 1).iterator.flatMap(gap => BigLetters.wrap(name, Inner - 2 - MascotCols - gap).map(_ -> gap))
    large.nextOption() match
      case Some((word, gap)) if word.size <= Mascot.size =>
        place(word, gap, 0, (GrinRow - word.size + 1).max(0))
      case Some((word, gap)) => place(word, gap, (word.size - Mascot.size) / 2, 0)
      case None =>
        val room = Inner - 2 - MascotCols - 3
        val upper = name.toUpperCase(java.util.Locale.ROOT)
        Seq(s"~ ${upper.mkString(" ")} ~", s"~ $upper ~").find(_.length <= room) match
          case Some(caption) => place(Seq(caption), 3, 0, 5)
          case None          => place(Nil, 0, 0, 0)

  /** The mascot and the fork's emblem side by side; under them the name in large letters with the animal as a caption
    * (`~ the polar bear ~`); where the letters do not fit, a spaced caption with the animal, shortened until it fits.
    */
  private[forkbanner] def emblemRows(name: String, emblem: ForkEmblem): Seq[String] =
    val gap = 5
    val left = ((Inner - (MascotCols + gap + ForkEmblem.AsciiCols)) / 2).max(1)
    val pictures =
      Mascot.zipAll(emblem.ascii, " " * MascotCols, "").map((m, e) => (" " * left + m + " " * gap + e).stripTrailing())
    val upper = name.toUpperCase(java.util.Locale.ROOT)
    val lettering = BigLetters.wrap(name, Inner - 2) match
      case Some(word) =>
        val pad = (Inner - word.map(_.length).max) / 2
        word.map(r => (" " * pad + r).stripTrailing()) ++ Seq("", centre(s"~ ${emblem.animal} ~", Inner))
      case None =>
        Seq(
          s"~ ${upper.mkString(" ")} ~   ${emblem.animal}",
          s"~ $upper ~   ${emblem.animal}",
          s"~ $upper ~",
          upper
        ).find(_.length <= Inner - 2).orElse(Some(upper.take(Inner - 2))).map(centre(_, Inner)).toSeq
    pictures ++ ("" +: lettering)

  /** `label` padded to the value column, then `value`, wrapped at a space (or anywhere in a long word) under it. */
  private def wrap(label: String, value: String, cols: Int): Seq[String] =
    // one column short of the border, so no value, the hash included, ever touches it
    val room = cols - LabelCols - 1
    val lines = Iterator
      .unfold(value) { rest =>
        Option.when(rest.nonEmpty) {
          if rest.length <= room then (rest, "")
          else
            val cut = rest.lastIndexOf(' ', room) match
              case i if i > 0 => i
              case _          => room
            (rest.take(cut), rest.drop(cut).stripLeading())
        }
      }
      .toSeq
    (if lines.isEmpty then Seq("") else lines).zipWithIndex.map((line, i) =>
      (if i == 0 then label.padTo(LabelCols, ' ') else " " * LabelCols) + line
    )

  private def centre(s: String, cols: Int): String = (" " * ((cols - s.length) / 2).max(0)) + s

/** A five-row block alphabet for fork names: letters, digits, `-`, `+`, `.` and `/`. Original fukuii lettering. */
object BigLetters:

  val Rows: Int = 5

  private val Glyphs: Map[Char, Seq[String]] = Map(
    'A' -> Seq(" ### ", "#   #", "#####", "#   #", "#   #"),
    'B' -> Seq("#### ", "#   #", "#### ", "#   #", "#### "),
    'C' -> Seq(" ####", "#    ", "#    ", "#    ", " ####"),
    'D' -> Seq("#### ", "#   #", "#   #", "#   #", "#### "),
    'E' -> Seq("#####", "#    ", "#### ", "#    ", "#####"),
    'F' -> Seq("#####", "#    ", "#### ", "#    ", "#    "),
    'G' -> Seq(" ####", "#    ", "#  ##", "#   #", " ### "),
    'H' -> Seq("#   #", "#   #", "#####", "#   #", "#   #"),
    'I' -> Seq("###", " # ", " # ", " # ", "###"),
    'J' -> Seq("  ###", "   # ", "   # ", "#  # ", " ##  "),
    'K' -> Seq("#   #", "#  # ", "###  ", "#  # ", "#   #"),
    'L' -> Seq("#    ", "#    ", "#    ", "#    ", "#####"),
    'M' -> Seq("#   #", "## ##", "# # #", "#   #", "#   #"),
    'N' -> Seq("#   #", "##  #", "# # #", "#  ##", "#   #"),
    'O' -> Seq(" ### ", "#   #", "#   #", "#   #", " ### "),
    'P' -> Seq("#### ", "#   #", "#### ", "#    ", "#    "),
    'Q' -> Seq(" ### ", "#   #", "# # #", "#  # ", " ## #"),
    'R' -> Seq("#### ", "#   #", "#### ", "#  # ", "#   #"),
    'S' -> Seq(" ####", "#    ", " ### ", "    #", "#### "),
    'T' -> Seq("#####", "  #  ", "  #  ", "  #  ", "  #  "),
    'U' -> Seq("#   #", "#   #", "#   #", "#   #", " ### "),
    'V' -> Seq("#   #", "#   #", "#   #", " # # ", "  #  "),
    'W' -> Seq("#   #", "#   #", "# # #", "# # #", " # # "),
    'X' -> Seq("#   #", " # # ", "  #  ", " # # ", "#   #"),
    'Y' -> Seq("#   #", " # # ", "  #  ", "  #  ", "  #  "),
    'Z' -> Seq("#####", "   # ", "  #  ", " #   ", "#####"),
    '0' -> Seq(" ### ", "#  ##", "# # #", "##  #", " ### "),
    '1' -> Seq(" # ", "## ", " # ", " # ", "###"),
    '2' -> Seq(" ### ", "#   #", "  ## ", " #   ", "#####"),
    '3' -> Seq("#### ", "    #", " ### ", "    #", "#### "),
    '4' -> Seq("#   #", "#   #", "#####", "    #", "    #"),
    '5' -> Seq("#####", "#    ", "#### ", "    #", "#### "),
    '6' -> Seq(" ### ", "#    ", "#### ", "#   #", " ### "),
    '7' -> Seq("#####", "    #", "   # ", "  #  ", "  #  "),
    '8' -> Seq(" ### ", "#   #", " ### ", "#   #", " ### "),
    '9' -> Seq(" ### ", "#   #", " ####", "    #", " ### "),
    '-' -> Seq("   ", "   ", "###", "   ", "   "),
    '+' -> Seq("     ", "  #  ", "#####", "  #  ", "     "),
    '.' -> Seq(" ", " ", " ", " ", "#"),
    '/' -> Seq("    #", "   # ", "  #  ", " #   ", "#    "),
    ' ' -> Seq("  ", "  ", "  ", "  ", "  ")
  )

  /** `text` in large letters, [[Rows]] rows, trailing spaces trimmed; None when it holds a character with no glyph. */
  def render(text: String): Option[Seq[String]] =
    val upper = text.toUpperCase(java.util.Locale.ROOT)
    Option.when(upper.nonEmpty && upper.forall(Glyphs.contains)) {
      val glyphs = upper.map(Glyphs)
      (0 until Rows).map(i => glyphs.map(_(i)).mkString(" ").stripTrailing())
    }

  /** `text` in large letters wrapped into lines no wider than `cols`, each centred on the widest, a blank row between
    * them. It breaks at a space, or after a `-` (`fusaka-` / `devnet-5`); `+` stays with the word after it. None when a
    * piece alone is wider, or has a character with no glyph.
    */
  def wrap(text: String, cols: Int): Option[Seq[String]] =
    val words = text.split(' ').filter(_.nonEmpty).foldLeft(Vector.empty[String]) {
      case (init :+ "+", w) => init :+ s"+$w"
      case (acc, w)         => acc :+ w
    }
    // each piece, and what joins it to the one before on a line: a space between words, nothing after a hyphen
    val pieces = words.flatMap { w =>
      val parts = w.split("(?<=-)").toVector.filter(_.nonEmpty)
      parts.zipWithIndex.map((p, i) => (if i == 0 then " " else "") -> p)
    }
    def fits(line: String) = render(line).filter(_.map(_.length).max <= cols)
    val lines = pieces.foldLeft(Option(Vector.empty[String])) {
      case (None, _)                                                          => None
      case (Some(done :+ last), (join, p)) if fits(last + join + p).isDefined => Some(done :+ (last + join + p))
      case (Some(done), (_, p))                                               => fits(p).map(_ => done :+ p)
    }
    lines.filter(_.nonEmpty).map { ls =>
      val blocks = ls.flatMap(render)
      val widest = blocks.map(_.map(_.length).max).max
      blocks.zipWithIndex.flatMap { (block, i) =>
        val pad = " " * ((widest - block.map(_.length).max) / 2)
        (if i > 0 then Seq("") else Nil) ++ block.map(r => (pad + r).stripTrailing())
      }
    }
