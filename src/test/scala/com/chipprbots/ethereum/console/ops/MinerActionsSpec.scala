package com.chipprbots.ethereum.console.ops

import scala.collection.mutable

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.console.Command
import com.chipprbots.ethereum.console.Commands
import com.chipprbots.ethereum.console.Key
import com.chipprbots.ethereum.console.MinerRow
import com.chipprbots.ethereum.console.Motion
import com.chipprbots.ethereum.console.Screen
import com.chipprbots.ethereum.console.TuiFixtures
import com.chipprbots.ethereum.console.Update
import com.chipprbots.ethereum.console.UpdateCtx
import com.chipprbots.ethereum.stratum.miners.ManagedMiners
import com.chipprbots.ethereum.testing.Tags.*

/** The `miner` action of the Ops view (spec 031 FR-068, S8c, T081a): a Disrupt refused for a miner with `write = false`
  * or one that stopped answering, a preview that says what will change (and what `restore` will do), and a pool's
  * password in no preview, dialog title, audit line, prompt history or result.
  */
class MinerActionsSpec extends AnyFlatSpec with Matchers with org.scalatest.LoneElement:

  private val Secret = "s3cr3t-PASSWORD"
  private val miners: Map[String, MinerRow] = TuiFixtures.managedMiners.map(m => m.name -> m).toMap

  private class Fake(rows: Map[String, MinerRow] = miners):
    val calls: mutable.Buffer[String] = mutable.Buffer.empty
    val handler: ActionHandler = StratumActions.minerHandler(
      StratumActions.Miners(
        miner = rows.get,
        pointUrl = _ => Right("stratum+tcp://192.0.2.10:8008"),
        defaultUser = name => Right(ManagedMiners.defaultUser(TuiFixtures.StratumLogin, name)),
        write = (name, w, _) =>
          calls += s"$name $w"
          Right(s"$name: ${w.word} done")
        ,
        pointHere = (name, url, user) =>
          calls += s"$name point-here $url $user"
          Right("pointed")
        ,
        restore = name =>
          calls += s"$name restore"
          Right("restored")
      )
    )

  private def request(params: (String, String)*): ActionRequest = ActionRequest(Actions.Miner.name, params.toVector)

  "The miner action" should "be one Disrupt in the registry" taggedAs UnitTest in {
    Actions.named("miner").map(_.risk) shouldBe Some(RiskClass.Disrupt)
  }

  it should "refuse every verb on a miner with write = false, and send nothing" taggedAs UnitTest in {
    val fake = new Fake
    for verb <- Commands.MinerVerbs do
      val r = request("name" -> "rig3", "verb" -> verb, "pool" -> "0", "url" -> "u", "user" -> "u", "pass" -> Secret)
      fake.handler.preview(r).refusal shouldBe Some(ManagedMiners.ReadOnly("rig3"))
      fake.handler.run(r, _ => ()) shouldBe Left(ManagedMiners.ReadOnly("rig3"))
    fake.calls shouldBe empty
  }

  it should "refuse a miner that did not answer its last poll" taggedAs UnitTest in {
    val down = miners.updated("antminer", miners("antminer").copy(write = true))
    val fake = new Fake(down)
    fake.handler.preview(request("name" -> "antminer", "verb" -> "restart")).refusal.get should include(
      "did not answer its last poll"
    )
    fake.calls shouldBe empty
  }

  it should "refuse a miner that is not registered" taggedAs UnitTest in {
    new Fake().handler.preview(request("name" -> "nope", "verb" -> "restart")).refusal.get should include(
      "no managed miner is named nope"
    )
  }

  it should "say what addpool adds with its password masked, and hand the password to the miner alone" taggedAs
    UnitTest in {
      val fake = new Fake
      val r = request(
        "name" -> "ipollo",
        "verb" -> "addpool",
        "url" -> "stratum+tcp://198.51.100.9:4444",
        "user" -> "u.w",
        "pass" -> Secret
      )
      val preview = fake.handler.preview(r)
      preview.refusal shouldBe None
      ((preview.lines ++ preview.figures).mkString("\n") should not).include(Secret)
      preview.lines.head should include("password ***")
      (r.text should not).include(Secret)
      r.text should include("pass=***")
      (r.toString should not).include(Secret)
      ActionRunner.line(r, "confirmed") shouldBe
        "action=miner params=name=ipollo,verb=addpool,url=stratum+tcp://198.51.100.9:4444,user=u.w,pass=*** " +
        "outcome=confirmed by=tui"
      val ran = fake.handler.run(r, _ => ())
      (ran.toOption.get should not).include(Secret)
      // the miner is handed it; what is written of the write is not
      (fake.calls.loneElement should not).include(Secret)
      r.param("pass") shouldBe Some(Secret)
    }

  it should "refuse switchpool to the active pool, and removepool of it" taggedAs UnitTest in {
    val fake = new Fake
    fake.handler.preview(request("name" -> "ipollo", "verb" -> "switchpool", "pool" -> "0")).refusal.get should include(
      "works for pool 0 already"
    )
    fake.handler.preview(request("name" -> "ipollo", "verb" -> "removepool", "pool" -> "0")).refusal.get should include(
      "switchpool to another first"
    )
    fake.handler.preview(request("name" -> "ipollo", "verb" -> "switchpool", "pool" -> "7")).refusal.get should include(
      "lists no pool 7"
    )
    fake.handler.run(request("name" -> "ipollo", "verb" -> "switchpool", "pool" -> "1"), _ => ()).isRight shouldBe true
    fake.calls.loneElement shouldBe "ipollo switchpool"
  }

  it should "refuse point-here while one is recorded, and say where restore goes back to" taggedAs UnitTest in {
    val fake = new Fake
    fake.handler.preview(request("name" -> "ipollo", "verb" -> "point-here")).refusal.get should include(
      "restore first"
    )
    val restore = fake.handler.preview(request("name" -> "ipollo", "verb" -> "restore"))
    restore.refusal shouldBe None
    restore.lines.mkString(" ") should include("back to stratum+tcp://198.51.100.7:4444")
    restore.lines.mkString(" ") should include("removes this node's pool, stratum+tcp://192.0.2.10:8008")
  }

  it should "preview point-here with the node's URL and coinbase user, and the pool restore returns to" taggedAs
    UnitTest in {
      val free = miners.updated(
        "ipollo",
        miners("ipollo").copy(
          point = None,
          pools = miners("ipollo").pools.map(p => p.copy(active = !p.ours))
        )
      )
      val fake = new Fake(free)
      val preview = fake.handler.preview(request("name" -> "ipollo", "verb" -> "point-here"))
      preview.refusal shouldBe None
      preview.lines.head shouldBe
        s"Adds this node's stratum, stratum+tcp://192.0.2.10:8008 as ${TuiFixtures.StratumLogin}.ipollo, to ipollo and " +
        "switches to it."
      preview.lines(1) should include("restore switches back to it")
      preview.lines(1) should include("stratum+tcp://198.51.100.7:4444")
      fake.handler.run(request("name" -> "ipollo", "verb" -> "point-here", "user" -> "0xabc.w"), _ => ())
      fake.calls.loneElement shouldBe "ipollo point-here stratum+tcp://192.0.2.10:8008 0xabc.w"
    }

  it should "refuse restore with no point-here recorded" taggedAs UnitTest in {
    val fake = new Fake(miners.updated("ipollo", miners("ipollo").copy(point = None)))
    fake.handler.preview(request("name" -> "ipollo", "verb" -> "restore")).refusal.get should include(
      "nothing to restore"
    )
    fake.handler.run(request("name" -> "ipollo", "verb" -> "restore"), _ => ()).isLeft shouldBe true
    fake.calls shouldBe empty
  }

  "The miner command" should "parse each verb, and refuse a comma in addpool's words" taggedAs UnitTest in {
    Commands.parse("miner ipollo") shouldBe Command.OpenMiner("ipollo")
    Commands.parse(s"miner ipollo addpool stratum+tcp://h:1 u $Secret") shouldBe Command.Act(
      request("name" -> "ipollo", "verb" -> "addpool", "url" -> "stratum+tcp://h:1", "user" -> "u", "pass" -> Secret)
    )
    Commands.parse("miner ipollo switchpool 01") shouldBe
      Command.Act(request("name" -> "ipollo", "verb" -> "switchpool", "pool" -> "1"))
    Commands.parse("miner ipollo restart") shouldBe Command.Act(request("name" -> "ipollo", "verb" -> "restart"))
    Commands.parse("miner ipollo point-here 0xabc.w stratum+tcp://h:1") shouldBe Command.Act(
      request("name" -> "ipollo", "verb" -> "point-here", "url" -> "stratum+tcp://h:1", "user" -> "0xabc.w")
    )
    Commands.parse("miner ipollo addpool stratum+tcp://h:1 u a,b") shouldBe a[Command.Usage]
    Commands.parse("miner ipollo switchpool x") shouldBe a[Command.Usage]
    Commands.parse("miner ipollo frobnicate") shouldBe a[Command.Usage]
    Commands.parse("miner") shouldBe a[Command.Usage]
  }

  it should "keep no password in the prompt's history" taggedAs UnitTest in {
    Commands.forHistory(s"miner ipollo addpool stratum+tcp://h:1 u $Secret") shouldBe
      "miner ipollo addpool stratum+tcp://h:1 u ***"
    Commands.forHistory("miner ipollo restart") shouldBe "miner ipollo restart"
    // a password typed where the user goes is not kept either
    Commands.forHistory(s"miner ipollo addpool stratum+tcp://h:1 $Secret") shouldBe
      "miner ipollo addpool stratum+tcp://h:1 ***"
    Commands.forHistory(s"miner ipollo addpool stratum+tcp://h:1 u $Secret extra") shouldBe
      "miner ipollo addpool stratum+tcp://h:1 ***"
    val ctx = UpdateCtx(page = 10, configuredMotion = Motion.Reduced)
    val typed = s":miner ipollo addpool stratum+tcp://198.51.100.9:4444 u $Secret"
    val after =
      (typed.map(Key.Char(_)) :+ Key.Enter).foldLeft(TuiFixtures.stratumMinersEtc())((s, k) => Update(s, k, ctx)._1)
    (after.promptHistory.mkString("\n") should not).include(Secret)
    after.promptHistory.last should endWith(" ***")
  }

  it should "open a registered miner's detail, and say which names there are for one that is not" taggedAs
    UnitTest in {
      val ctx = UpdateCtx(page = 10, configuredMotion = Motion.Reduced)
      def run(line: String) =
        ((Key.Char(':') +: line.map(Key.Char(_))) :+ Key.Enter).foldLeft(TuiFixtures.stratumMinersEtc())((s, k) =>
          Update(s, k, ctx)._1
        )
      run("miner IPOLLO").screen shouldBe Some(Screen.MinerDetail("ipollo"))
      run("miner nope").notice.get should include("ipollo, antminer, rig3")
    }

  it should "show no password in any frame: the dialog it opens, and the Ops view after it ran" taggedAs UnitTest in {
    val ctx = UpdateCtx(page = 10, configuredMotion = Motion.Reduced)
    val typed = s":miner ipollo addpool stratum+tcp://198.51.100.9:4444 u $Secret"
    val dialog =
      (typed.map(Key.Char(_)) :+ Key.Enter).foldLeft(TuiFixtures.stratumMinersEtc())((s, k) => Update(s, k, ctx)._1)
    val request = ActionRequest(
      Actions.Miner.name,
      Vector(
        "name" -> "ipollo",
        "verb" -> "addpool",
        "url" -> "stratum+tcp://198.51.100.9:4444",
        "user" -> "u",
        "pass" -> Secret
      )
    )
    val ran = TuiFixtures
      .stratumMinersEtc()
      .withView(com.chipprbots.ethereum.console.TuiView.Ops)
      .withActions(
        ActionsView(
          running = Vector(ActionActivity(request, TuiFixtures.Now, "sending")),
          history = Vector(ActionRecord(request, ActionOutcome.Confirmed("ipollo: addpool done"), TuiFixtures.Now))
        )
      )
    val renderer = com.chipprbots.ethereum.console.TuiRenderer(com.chipprbots.ethereum.console.TuiConfig.default)
    for state <- Seq(dialog, ran); (w, h) <- Seq(80 -> 24, 120 -> 40, 160 -> 48) do
      val frame = renderer.render(state.copy(motion = Motion.Reduced), w, h).map(_.toString).mkString("\n")
      withClue(s"${w}x$h: ")((frame should not).include(Secret))
    // the dialog is the miner action's (its title is cut before the password at every width)
    renderer.render(dialog.copy(motion = Motion.Reduced), 160, 48).map(_.toString).mkString should include(
      "Disrupt: miner name=ipollo verb=addpool"
    )
  }
