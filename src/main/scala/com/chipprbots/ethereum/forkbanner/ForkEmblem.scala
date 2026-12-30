package com.chipprbots.ethereum.forkbanner

/** A fork's emblem (spec 036): the animal its community marks it with, drawn beside the mascot in the log banner and on
  * the TUI's fork-event card. Glamsterdam is the polar bear, Hegotá the goat; a fork without one is drawn without.
  *
  * @param animal
  *   what the emblem is, as the banner's caption names it: `the polar bear`
  * @param pixels
  *   [[Size]] x [[Size]] pixels, one character a pixel in [[ForkEmblem.Colours]]'s vocabulary, `.` transparent
  * @param ascii
  *   [[AsciiCols]] x [[AsciiRows]], printable ASCII only (FR-007)
  */
final case class ForkEmblem(animal: String, pixels: Seq[String], ascii: Seq[String])

object ForkEmblem:

  val Size: Int = 22
  val AsciiCols: Int = 22
  val AsciiRows: Int = 9

  val PolarBear: ForkEmblem = ForkEmblem("the polar bear", ForkEmblemArt.PolarBearPixels, ForkEmblemArt.PolarBearAscii)
  val Goat: ForkEmblem = ForkEmblem("the goat", ForkEmblemArt.GoatPixels, ForkEmblemArt.GoatAscii)

  /** By the schedule's name for the fork ([[com.chipprbots.ethereum.MilestoneLog]]'s), the one place names come from
    * (FR-012).
    */
  val ByFork: Map[String, ForkEmblem] = Map("Amsterdam" -> PolarBear, "Bogota" -> Goat)

  /** The emblem of the first of `forks` that has one. */
  def of(forks: Seq[String]): Option[ForkEmblem] = forks.iterator.flatMap(ByFork.get).nextOption()

  /** The emblems' colours, xterm-256 indices: outline, eyes, white; the bear's fur, shade, ice blue and nose; the
    * goat's cream, shade, horns, iris; pink for a tongue, a nose and an inner ear.
    */
  val Colours: Map[Char, Int] = Map(
    'K' -> 16,
    'k' -> 234,
    'W' -> 231,
    'F' -> 254,
    'f' -> 250,
    'i' -> 153,
    'N' -> 236,
    'n' -> 244,
    'B' -> 230,
    'b' -> 187,
    'R' -> 137,
    'r' -> 94,
    'Y' -> 214,
    'T' -> 211,
    'g' -> 250
  )
