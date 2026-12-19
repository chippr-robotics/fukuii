package com.chipprbots.ethereum.forkbanner

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.forkid.ForkId
import com.chipprbots.ethereum.testing.Tags.*

import ForkBannerFixtures.*

/** The banner's text (spec 036 FR-003, FR-007, FR-008, FR-012), and the checks its art review set (plan: art review):
  * every box row exactly 80 columns, ASCII only, no control sequence, the hash clear of the border, the full fork name
  * present, the two halves of the timestamp row agreeing, and no name that makes it throw.
  */
class ForkBannerSpec extends AnyFlatSpec with Matchers:

  private val samples = Seq(
    crossing(),
    crossing(Seq("Amsterdam"), "sepolia", 11155111, 9876543, 1791294816L),
    crossing(Seq("Osaka", "BPO1"), "devnet-7", BigInt(7032118028L), 42, 1800000000L),
    crossing(Seq("Constantinople"), "mordor", 63, 15000000, 1800000000L),
    crossing(Seq("Stinger"), "mordor", 63, 16000000, 1801000000L),
    crossing(Seq("fusaka-devnet-5"), "fusaka-devnet-5", 7032118028L, 77, 1800000000L)
  )

  private def boxOf(c: ForkCrossing) = ForkBanner.box(c, "0.9.0")

  private def wellFormed(c: ForkCrossing): Unit =
    val box = boxOf(c)
    all(box.map(_.length)) shouldBe ForkBanner.Width
    (all(box) should fullyMatch).regex("[\\x20-\\x7e]*")
    box.head shouldBe box.last
    (box.head should fullyMatch).regex("\\+-+\\+")
    box.find(_.startsWith("| hash")).get should endWith(" |")
    all(box.filter(_.startsWith("| "))) should endWith(" |")
    // the whole name, over as many rows as it wraps to
    val forkRows = box
      .dropWhile(!_.startsWith("| fork      "))
      .takeWhile(r => r.startsWith("| fork") || r.startsWith("|           "))
    forkRows.map(_.drop(12).dropRight(1)).mkString.filterNot(_ == ' ') shouldBe
      ForkBanner.forkNames(c.forks).filterNot(_ == ' ')

  "The banner" should "keep every row within the box, in ASCII, for each sample" taggedAs UnitTest in {
    samples.foreach(wellFormed)
  }

  it should "tie every value to the chain (FR-003, FR-008)" taggedAs UnitTest in {
    val c = crossing()
    val text = ForkBanner.message(c, "0.9.0")
    text.linesIterator.next() shouldBe "Fork Wasp activated: Ethereum Classic, chain 61, block 23456789"
    text should include("| network   Ethereum Classic (chain id 61)")
    text should include("| block     23456789 ")
    text should include(s"| hash      ${c.hash} |")
    text should include("| fork id   0xbe46d57c (next 23456789)  ->  0x7fd1bb25 (next 0)")
    text should include("| client    fukuii 0.9.0")
  }

  it should "write the timestamp's date from the same number it prints, so the two always agree" taggedAs UnitTest in {
    val fmt = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC)
    samples.foreach { c =>
      val row = boxOf(c).find(_.startsWith("| timestamp")).get
      val Pattern = """\| timestamp (.+ UTC)  \(unix (\d+)\)\s*\|""".r
      row match
        case Pattern(date, unix) => fmt.format(Instant.ofEpochSecond(unix.toLong)) shouldBe date
        case other               => fail(s"not a timestamp row: $other")
    }
    // the review's catch: 1797000000 is 14:40, not 13:20
    boxOf(crossing()).find(_.startsWith("| timestamp")).get should include("2026-12-11 14:40:00 UTC")
  }

  it should "name a fork as it is named (Glamsterdam, Hegota; Wasp, Stinger), and the network once (FR-012)" taggedAs UnitTest in {
    ForkBanner.forkNames(Seq("Amsterdam")) shouldBe "Glamsterdam"
    ForkBanner.forkNames(Seq("Bogota")) shouldBe "Hegota" // ASCII in the log (FR-007)
    ForkBanner.displayNames(Seq("Bogota")) shouldBe "Hegotá" // the TUI keeps the accent
    ForkBanner.forkNames(Seq("Wasp", "Stinger")) shouldBe "Wasp + Stinger"
    ForkBanner.forkNames(Seq("Osaka", "BPO1")) shouldBe "Osaka + BPO1"
    ForkBanner.networkName("sepolia", 11155111) shouldBe "Sepolia"
    ForkBanner.networkName("etc", 61) shouldBe "Ethereum Classic"
    ForkBanner.networkName("my-mordor", 63) shouldBe "Mordor (my-mordor)"
    ForkBanner.networkName("devnet-7", 99) shouldBe "devnet-7"
  }

  it should "draw the name in large letters beside the mascot, wrapping rather than cutting" taggedAs UnitTest in {
    val wasp = boxOf(crossing())
    wasp.exists(_.contains("[#]| ( @ ) ( @ ) |[#]")) shouldBe true
    wasp.exists(_.contains("#   #  ###   #### ####")) shouldBe true
    // two forks wrap with the + on the second line, which starts with it
    val osaka = ForkBanner.artRows("Osaka + BPO1")
    BigLetters.wrap("Osaka + BPO1", 52).get.size shouldBe 11
    osaka.size shouldBe 11
    // a name too long for large letters becomes a caption, never a cut word
    ForkBanner.artRows("Constantinople").exists(_.contains("~ C O N S T A N T I N O P L E ~")) shouldBe true
    // a hyphenated devnet name breaks after its hyphens
    BigLetters.wrap("fusaka-devnet-5", 52).map(_.size) shouldBe Some(11)
  }

  it should "never throw, whatever the name, and keep the box well formed" taggedAs UnitTest in {
    val rnd = new scala.util.Random(36)
    val alphabet = ('a' to 'z') ++ ('A' to 'Z') ++ ('0' to '9') ++ " -+./_!?:"
    val names = Seq("", " ", "+", "a" * 200, "Wasp " * 30, "\u00e9t\u00e9") ++
      (1 to 300).map(_ => Seq.fill(rnd.nextInt(40))(alphabet(rnd.nextInt(alphabet.size))).mkString)
    names.foreach(n => wellFormed(crossing(forks = Seq(n).filter(_.nonEmpty))))
  }

  it should "write the fork id as EIP-2124 states it, next 0 when none is next" taggedAs UnitTest in {
    ForkBanner.forkId(ForkId(BigInt("fc64ec04", 16), Some(1150000))) shouldBe "0xfc64ec04 (next 1150000)"
    ForkBanner.forkId(ForkId(BigInt("0000abcd", 16), None)) shouldBe "0x0000abcd (next 0)"
  }

  it should "print the samples for review" taggedAs UnitTest in {
    val out = sys.env.get("FORK_BANNER_SAMPLES")
    out.foreach { path =>
      val text = samples.map(c => ForkBanner.message(c, "0.9.0")).mkString("\n\n")
      java.nio.file.Files.writeString(java.nio.file.Paths.get(path), text)
    }
    succeed
  }
