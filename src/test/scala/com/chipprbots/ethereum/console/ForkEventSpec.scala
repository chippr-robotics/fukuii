package com.chipprbots.ethereum.console

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.console.widgets.ForkEventArt
import com.chipprbots.ethereum.console.widgets.ForkEventCard
import com.chipprbots.ethereum.forkbanner.ForkBannerFixtures
import com.chipprbots.ethereum.forkbanner.ForkCrossing
import com.chipprbots.ethereum.forkbanner.ForkEmblem
import com.chipprbots.ethereum.testing.Tags.*

/** The fork event in the TUI (spec 036 US3, FR-010, FR-011, FR-013): the card a live crossing opens over the body, how
  * long it stays, Esc, the setting that turns it off, the three graphics modes, and the Chain view's list.
  */
class ForkEventSpec extends AnyFlatSpec with Matchers:

  private val renderer = TuiRenderer(TuiConfig.default)
  private val artRenderer = TuiRenderer(TuiConfig.default, TuiFixtures.art)
  private val wasp: ForkCrossing = ForkBannerFixtures.crossing(number = 21_884_102)
  private val synced: TuiState = TuiFixtures.syncedEtc()
  private val sizes: Seq[(Int, Int)] = Seq((80, 24), (120, 40), (160, 48))

  /** `s` as the probe reads it at `now` plus `seconds`, with `crossings` recorded. */
  private def read(s: TuiState, crossings: Seq[ForkCrossing], seconds: Long = 0): TuiState =
    val snap = s.snapshot.get
    val at = snap.now.plusSeconds(seconds)
    s.withStatus(snap.copy(now = at, local = snap.local.copy(forkCrossings = crossings)))

  private def crossed(motion: Motion = Motion.Full, graphics: GraphicsMode = GraphicsMode.Text): TuiState =
    read(synced.copy(motion = motion, graphics = graphics), Nil).pipe(read(_, Seq(wasp), 1))

  extension [A](a: A) private def pipe[B](f: A => B): B = f(a)

  private def lines(s: TuiState, w: Int, h: Int) = renderer.frame(s, w, h)

  "A live crossing" should "open the fork event once, and close it 30 s after it was first read" taggedAs (UnitTest) in {
    val opened = crossed()
    opened.forkEvent.map(_.crossing) shouldBe Some(wasp)
    opened.forkCrossingsSeen shouldBe 1
    read(opened, Seq(wasp), 20).forkEvent.map(_.since) shouldBe opened.forkEvent.map(_.since) // the same event
    read(opened, Seq(wasp), 31).forkEvent shouldBe None
    read(read(opened, Seq(wasp), 31), Seq(wasp), 32).forkEvent shouldBe None // a crossing opens it once
  }

  it should "open a second crossing's event over the first" taggedAs (UnitTest) in {
    val next = wasp.copy(forks = Seq("Stinger"), number = wasp.number + 1000)
    read(crossed(), Seq(wasp, next), 5).forkEvent.map(_.crossing) shouldBe Some(next)
  }

  it should "open nothing when the operator turned the event off, and not open later when it is turned back on" taggedAs (
    UnitTest
  ) in {
    val off = synced.copy(nodeSettings = synced.nodeSettings.copy(forkEvent = false))
    val s = read(read(off, Nil), Seq(wasp), 1)
    s.forkEvent shouldBe None
    s.forkCrossingsSeen shouldBe 1
    read(s.copy(nodeSettings = synced.nodeSettings), Seq(wasp), 2).forkEvent shouldBe None
  }

  it should "close on the frame clock when the probe stops answering" taggedAs (UnitTest) in {
    val opened = crossed()
    val since = opened.forkEvent.get.since
    opened.copy(now = since.plusSeconds(29)).nextFrame(None).forkEvent should not be empty
    opened.copy(now = since.plusSeconds(30)).nextFrame(None).forkEvent shouldBe None
  }

  it should "open on the first snapshot the TUI reads, for a crossing recorded before it started" taggedAs (UnitTest) in {
    read(synced, Seq(wasp)).forkEvent.map(_.crossing) shouldBe Some(wasp)
  }

  "Esc" should "close Help before the fork event" taggedAs (UnitTest) in {
    val ctx = UpdateCtx(page = 10, configuredMotion = Motion.Full)
    val helped = crossed().copy(helpOpen = true)
    val (once, _) = Update(helped, Key.Esc, ctx)
    once.helpOpen shouldBe false
    once.forkEvent should not be empty
    Update(once, Key.Esc, ctx)._1.forkEvent shouldBe None
  }

  it should "close the fork event first, and leave the screen as it was" taggedAs (UnitTest) in {
    val ctx = UpdateCtx(page = 10, configuredMotion = Motion.Full)
    val opened = crossed().withView(TuiView.Peers)
    val (closed, _) = Update(opened, Key.Esc, ctx)
    closed.forkEvent shouldBe None
    closed.view shouldBe TuiView.Peers
    closed.screen shouldBe opened.screen
  }

  "The fork event card" should "fit every size in every graphics mode, and name the fork and the block" taggedAs (
    UnitTest
  ) in {
    val modes = Seq(GraphicsMode.Text, GraphicsMode.Block, GraphicsMode.Pixel(TuiFixtures.Cell))
    for (w, h) <- sizes; mode <- modes do
      withClue(s"$w x $h $mode: ") {
        val f = lines(crossed(graphics = mode), w, h)
        f.lines should have size h.toLong
        all(f.lines.map(_.columnLength())) shouldBe w
        val shown = f.lines.map(_.toString).mkString("\n")
        shown should include("F O R K   A C T I V A T E D")
        shown should include("Wasp")
        shown should include("21,884,102")
        shown should include("0x7fd1bb25")
        val pictures = f.regions.filter(_.id == "fork-event")
        mode match
          case GraphicsMode.Pixel(_) =>
            pictures.map(r => (r.cols, r.rows)) shouldBe Seq((ForkEventCard.ArtCols, ForkEventCard.ArtRows))
          case _ => pictures shouldBe empty
      }
  }

  it should "show the whole hash, wrapped rather than cut, and the hint whole, at every size" taggedAs (UnitTest) in {
    val modes = Seq(GraphicsMode.Text, GraphicsMode.Block, GraphicsMode.Pixel(TuiFixtures.Cell))
    for (w, h) <- sizes :+ (60, 16); mode <- modes do
      withClue(s"$w x $h $mode: ") {
        val rows = lines(crossed(graphics = mode), w, h).lines.map(_.toString)
        val hashRows = rows.dropWhile(!_.contains("hash     0x")).take(2)
        val digits = hashRows.flatMap(_.split("\\s+").filter(_.matches("(0x)?[0-9a-f]{8,}"))).mkString
        digits shouldBe wasp.hash
        rows.exists(_.contains("Esc dismiss")) shouldBe true
        rows.exists(_.contains("Esc dismiss …")) shouldBe false
      }
  }

  it should "drop the art and keep the facts where the body is too narrow for both" taggedAs (UnitTest) in {
    val rows = lines(crossed(graphics = GraphicsMode.Text), 60, 16).lines.map(_.toString)
    (rows.mkString("\n") should not).include("( @ )")
    rows.mkString("\n") should include("F O R K")
    rows.mkString("\n") should include("Wasp")
  }

  it should "draw the fork's emblem beside the facts, or in the mascot's place where both do not fit" taggedAs (
    UnitTest
  ) in {
    val glamsterdam = wasp.copy(forks = Seq("Amsterdam"))
    def at(mode: GraphicsMode, w: Int, h: Int) =
      val s = read(read(synced.copy(graphics = mode, motion = Motion.Reduced), Nil), Seq(glamsterdam), 1)
      lines(s, w, h)
    // wide: the mascot, the facts and the bear, each an image in pixel mode
    at(GraphicsMode.Pixel(TuiFixtures.Cell), 160, 48).regions
      .filter(_.id.startsWith("fork-"))
      .map(r => (r.id, r.alt)) shouldBe
      Seq("fork-event" -> "FORK", "fork-emblem" -> "BEAR")
    // 80 columns of text: no room for both, so the bear, which names the fork, and no mascot
    val text = at(GraphicsMode.Text, 80, 24).lines.map(_.toString).mkString("\n")
    text should include(ForkEmblem.PolarBear.ascii(5).trim)
    (text should not).include("( @ ) ( @ )")
    text should include("Glamsterdam")
    // Wasp has no emblem: the mascot only
    lines(crossed(graphics = GraphicsMode.Pixel(TuiFixtures.Cell)), 160, 48).regions
      .map(_.id)
      .filter(_.startsWith("fork-")) shouldBe
      Seq("fork-event")
  }

  it should "draw the mascot in text mode and half blocks in block mode" taggedAs (UnitTest) in {
    val text = lines(crossed(graphics = GraphicsMode.Text), 120, 40).lines.map(_.toString).mkString("\n")
    text should include("( @ ) ( @ )")
    val block = lines(crossed(graphics = GraphicsMode.Block), 120, 40).lines.map(_.toString).mkString("\n")
    block should include("▀")
  }

  it should "not draw the panels' pictures under it" taggedAs (UnitTest) in {
    val f = lines(crossed(graphics = GraphicsMode.Pixel(TuiFixtures.Cell)), 160, 48)
    val card = f.regions.find(_.id == "fork-event").get
    val others = f.regions.filterNot(_.id == "fork-event")
    all(others.map(r => r.row + r.rows <= card.row - 1 || r.row >= card.row + card.rows + 1)) shouldBe true
  }

  it should "hide the idle mascot beside the logs while it is up, and draw it again once it closes" taggedAs (
    UnitTest
  ) in {
    // B-1045, B-1047: at 160 columns the panel's idle mascot, the card's mascot and the emblem read as three faces
    val glamsterdam = read(
      read(synced.copy(graphics = GraphicsMode.Pixel(TuiFixtures.Cell), motion = Motion.Reduced), Nil),
      Seq(wasp.copy(forks = Seq("Amsterdam"))),
      1
    )
    val before = read(synced.copy(graphics = GraphicsMode.Pixel(TuiFixtures.Cell), motion = Motion.Reduced), Nil)
    def ids(s: TuiState) = artRenderer.frame(s, 160, 48).regions.map(_.id)
    ids(before) should contain("mascot")
    (ids(glamsterdam) should not).contain("mascot")
    ids(read(glamsterdam, Seq(wasp.copy(forks = Seq("Amsterdam"))), 31)) should contain("mascot")
  }

  it should "shrink to one line on a body too short for the card" taggedAs (UnitTest) in {
    val body = Seq.fill(6)(new org.jline.utils.AttributedString(" " * 60))
    val s = crossed()
    val c = panels.Ctx(s, Tier.S, TuiGlyphs.of(s.glyphs), TuiTheme.Ansi16, TuiConfig.default)
    val drawn = ForkEventCard.over(body, s.forkEvent.get, 60, c)
    drawn.covers.size shouldBe 1
    drawn.rows(drawn.covers.head).toString should include("Fork Wasp activated")
    drawn.rows(drawn.covers.head).toString should include("block 21,884,102")
    drawn.regions shouldBe empty
  }

  it should "move its confetti under full motion only" taggedAs (UnitTest) in {
    val full = crossed(Motion.Full)
    (0 until 8).map(i => ForkEventCard.frame(full.copy(tick = full.tick + i))).distinct should have size 2
    val reduced = crossed(Motion.Reduced)
    (0 until 8).map(i => ForkEventCard.frame(reduced.copy(tick = reduced.tick + i))).distinct shouldBe Seq(0)
  }

  "The fork event art" should "be two 28 x 26 frames in the card's colours, differing in the confetti only" taggedAs (
    UnitTest
  ) in {
    ForkEventArt.Frames should have size 2
    for f <- ForkEventArt.Frames do
      f should have size (ForkEventCard.ArtRows * 2).toLong
      all(f.map(_.length)) shouldBe ForkEventCard.ArtCols
      f.mkString.toSet.diff(ForkEventCard.Colours.keySet + '.') shouldBe empty
    // the alien does not move: every cell that is not confetti or the antenna balls is the same in both frames
    val confetti = "YPCOVLA".toSet
    val (a, b) = (ForkEventArt.Frames(0).mkString, ForkEventArt.Frames(1).mkString)
    a.zip(b)
      .filter((x, y) => x != y)
      .forall((x, y) => (confetti + '.').contains(x) && (confetti + '.').contains(y)) shouldBe true
  }

  "The Chain view" should "list the forks this node crossed live" taggedAs (UnitTest) in {
    val s = read(synced, Seq(wasp)).copy(forkEvent = None).withView(TuiView.Chain)
    val shown = renderer.render(s, 160, 48).map(_.toString).mkString("\n")
    shown should include("Crossed live by this node")
    shown should include("Wasp")
    shown should include("block 21,884,102")
    val none = renderer.render(synced.withView(TuiView.Chain), 160, 48).map(_.toString).mkString("\n")
    (none should not).include("Crossed live by this node")
  }
