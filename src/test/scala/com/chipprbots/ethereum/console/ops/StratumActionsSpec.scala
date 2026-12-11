package com.chipprbots.ethereum.console.ops

import scala.collection.mutable

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.console.Command
import com.chipprbots.ethereum.console.Commands
import com.chipprbots.ethereum.testing.Tags.*

/** The stratum actions of the Ops view (spec 031 S8, T081, FR-063): ban, unban, kick, drain and resume, each a Disrupt
  * that calls the function its admin method calls, with a preview that says what will change, and refused where it
  * would change nothing.
  */
class StratumActionsSpec extends AnyFlatSpec with Matchers:

  private val Login = "0x00000000000000000000000000000000000c0ffe"
  private val SessionA = "0a1b2c3d4e5f60718293a4b5c6d7e8f9"
  private val SessionB = "0a1b2c3d99999999999999999999999f"
  private val SessionC = "c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0"
  private val SessionD = "d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0d0"
  private val SessionE = "e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0"

  private def ip(text: String): java.net.InetAddress = java.net.InetAddress.getByName(text)

  private class Fake(draining: Boolean = false, banned: Seq[(String, Long)] = Nil):
    val calls: mutable.Buffer[String] = mutable.Buffer.empty
    val handlers: Map[String, ActionHandler] = StratumActions.handlers(
      StratumActions.Node(
        sessions = () =>
          Seq(
            StratumActions.Session(SessionA, Some(Login), Some("rig1"), "192.0.2.10:40000", ip("192.0.2.10")),
            StratumActions.Session(SessionB, None, None, "192.0.2.11:40001", ip("192.0.2.11")),
            // two IPv6 sessions in one /64, and one in another
            StratumActions.Session(SessionC, None, None, "[2001:db8::1]:40002", ip("2001:db8::1")),
            StratumActions.Session(SessionD, None, None, "[2001:db8::ffff:2]:40003", ip("2001:db8::ffff:2")),
            StratumActions.Session(SessionE, None, None, "[2001:db8:0:1::1]:40004", ip("2001:db8:0:1::1"))
          ),
        bans = () => banned,
        draining = () => draining,
        connections = () => 2,
        ban = (k, s, r) =>
          calls += s"ban $k $s $r"
          Right(())
        ,
        unban = k =>
          calls += s"unban $k"
          Right(banned.exists(_._1 == k))
        ,
        kick = id =>
          calls += s"kick $id"
          Right(true)
        ,
        drain = () =>
          calls += "drain"
          Right(!draining)
        ,
        resume = () =>
          calls += "resume"
          Right(draining)
      )
    )
    def preview(r: ActionRequest): Preview = handlers(r.action).preview(r)
    def run(r: ActionRequest): Either[String, String] = handlers(r.action).run(r, _ => ())

  private def act(line: String): ActionRequest = Commands.parse(line) match
    case Command.Act(request) => request
    case other                => fail(s"$line parsed as $other")

  "The stratum actions" should "be five Disrupt actions of the registry" taggedAs UnitTest in {
    new Fake().handlers.keySet shouldBe Set(
      "stratum ban",
      "stratum unban",
      "stratum kick",
      "stratum drain",
      "stratum resume"
    )
    for name <- new Fake().handlers.keySet do Actions.named(name).map(_.risk) shouldBe Some(RiskClass.Disrupt)
  }

  "stratum ban" should "take an ip or a login, bare or as a key, and a length, and call admin_stratumBan's function" taggedAs UnitTest in {
    act("stratum ban 192.0.2.10 1h") shouldBe
      ActionRequest(Actions.StratumBan.name, Vector("key" -> "ip:192.0.2.10", "seconds" -> "3600"))
    act(s"stratum ban login:$Login 30m").param("key") shouldBe Some(s"login:$Login")
    act(s"stratum ban $Login 7d").param("seconds") shouldBe Some("604800")
    val f = new Fake()
    val ban = act("stratum ban ip:192.0.2.10 90s")
    val preview = f.preview(ban)
    preview.refusal shouldBe None
    preview.lines.head should include("Bans ip:192.0.2.10 for 1m 30s")
    preview.figures shouldBe Vector("1 session open would close")
    f.run(ban) shouldBe Right("ip:192.0.2.10 banned for 1m 30s")
    f.calls shouldBe mutable.Buffer(s"ban ip:192.0.2.10 90 ${StratumActions.Reason}")
  }

  it should "count the sessions an IPv6 ban would close by the address's /64, as the policy bans, not by its text" taggedAs UnitTest in {
    val f = new Fake()
    // 192.0.2.1 is no prefix match of 192.0.2.10 or .11
    f.preview(act("stratum ban 192.0.2.1 1h")).figures shouldBe Vector("0 sessions open would close")
    f.preview(act("stratum ban 2001:db8::1 1h")).figures shouldBe Vector("2 sessions open would close")
    f.preview(act("stratum ban 2001:db8:0:1::9 1h")).figures shouldBe Vector("1 session open would close")
    // an IPv4-mapped IPv6 address is the IPv4 address
    f.preview(act("stratum ban ::ffff:192.0.2.10 1h")).figures shouldBe Vector("1 session open would close")
    f.preview(act(s"stratum ban $Login 1h")).figures shouldBe Vector("1 session open would close")
  }

  it should "say how it is used for a key that is neither, or a length out of 1 s to 30 days" taggedAs UnitTest in {
    for line <- Seq(
        "stratum ban miner.example 1h",
        "stratum ban 192.0.2.10",
        "stratum ban 192.0.2.10 31d",
        "stratum ban"
      )
    do Commands.parse(line) shouldBe a[Command.Usage]
  }

  "stratum unban" should "be refused for a key not banned, and lift one that is" taggedAs UnitTest in {
    new Fake().preview(act("stratum unban 192.0.2.10")).refusal shouldBe Some("ip:192.0.2.10 is not banned")
    val f = new Fake(banned = Seq("ip:192.0.2.10" -> 0L))
    f.preview(act("stratum unban 192.0.2.10")).refusal shouldBe None
    f.run(act("stratum unban 192.0.2.10")) shouldBe Right("ip:192.0.2.10 unbanned")
  }

  "stratum kick" should "name one open session by the start of its id, and refuse a prefix that names none or two" taggedAs UnitTest in {
    val f = new Fake()
    f.preview(act("stratum kick 0a1b2c3d4e")).lines.head should include(s"$Login.rig1")
    f.preview(act("stratum kick 0a1b2c3d")).refusal.getOrElse("") should include("2 sessions")
    f.preview(act("stratum kick ffffff")).refusal.getOrElse("") should include("no session open")
    f.preview(act("stratum kick 0a1b")).refusal.getOrElse("") should include("at least 6 hex digits")
    f.run(act("stratum kick 0a1b2c3d4e")) shouldBe Right(s"session ${SessionA.take(12)} closed")
    f.calls shouldBe mutable.Buffer(s"kick $SessionA")
  }

  "stratum drain and resume" should "each be refused where it would change nothing" taggedAs UnitTest in {
    val open = new Fake(draining = false)
    open.preview(act("stratum drain")).refusal shouldBe None
    open.preview(act("stratum drain")).figures shouldBe Vector("2 connections open")
    open.preview(act("stratum resume")).refusal shouldBe defined
    open.run(act("stratum drain")) shouldBe Right("stratum drained: new connections are refused")
    val drained = new Fake(draining = true)
    drained.preview(act("stratum drain")).refusal shouldBe defined
    drained.run(act("stratum resume")) shouldBe Right("stratum resumed: new connections are accepted")
  }

  "A ban length" should "be read in the forms an operator types" taggedAs UnitTest in {
    StratumActions.seconds("90") shouldBe Some(90L)
    StratumActions.seconds("15m") shouldBe Some(900L)
    StratumActions.seconds("30d") shouldBe Some(StratumActions.MaxBanSeconds)
    StratumActions.seconds("0") shouldBe None
    StratumActions.seconds("1w") shouldBe None
  }
