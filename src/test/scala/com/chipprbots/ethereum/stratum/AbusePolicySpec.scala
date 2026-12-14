package com.chipprbots.ethereum.stratum

import java.net.InetAddress
import java.util.concurrent.atomic.AtomicLong

import scala.collection.mutable
import scala.concurrent.duration.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S6 (T058, research R-15): the abuse policy on a manual clock. Each score strikes an address; strikes within
  * `window` escalate throttle, then disconnect, then a ban that expires; busy throttles and never bans; a whitelisted
  * address is never banned, and its submits are still judged like any other; a login is never banned automatically.
  */
class AbusePolicySpec extends AnyFlatSpec with Matchers:

  private val miner = InetAddress.getByName("192.0.2.10")
  private val farm = InetAddress.getByName("198.51.100.7")
  private val login = Address("0x00000000000000000000000000000000000c0ffe")

  private class Fixture(settings: AbuseSettings = AbuseSettings()):
    val clock = new AtomicLong(1_000_000L)
    val actions: mutable.Buffer[AbuseAction] = mutable.Buffer.empty
    val policy = new AbusePolicy(settings, () => clock.get(), actions += _)
    def advance(d: FiniteDuration): Unit = clock.addAndGet(d.toMillis): Unit

    /** `n` judged submits from `ip`, `invalid` of them invalid; the actions they caused. */
    def shares(ip: InetAddress, n: Int, invalid: Int): Seq[AbuseAction] =
      (0 until n).flatMap { i =>
        policy.onShare(ip, if i < invalid then SubmitOutcome.Invalid else SubmitOutcome.Share)
      }

  "The invalid ratio" should "be judged only after check-after-shares submits" taggedAs UnitTest in {
    val f = new Fixture()
    // 29 invalid of 29: not judged yet
    f.shares(miner, 29, 29) shouldBe empty
    f.policy.onShare(miner, SubmitOutcome.Invalid) shouldBe Some(AbuseAction.Throttle)
    f.policy.throttled(miner) shouldBe true
  }

  it should "not strike an address at or below the ratio, and start its count again after each judgement" taggedAs UnitTest in {
    val f = new Fixture()
    // 9 of 30 is 0.3: not above
    f.shares(miner, 30, 9) shouldBe empty
    // the count started again: 29 more invalid are not judged
    f.shares(miner, 29, 29) shouldBe empty
    f.policy.throttled(miner) shouldBe false
  }

  it should "count low-difficulty and duplicate submits as invalid, and busy as no submit" taggedAs UnitTest in {
    val f = new Fixture(AbuseSettings(checkAfterShares = 4, invalidRatio = 0.5))
    Seq(SubmitOutcome.Busy, SubmitOutcome.Busy).flatMap(f.policy.onShare(miner, _)) shouldBe empty
    f.policy.onShare(miner, SubmitOutcome.LowDifficulty) shouldBe None
    f.policy.onShare(miner, SubmitOutcome.Duplicate) shouldBe None
    f.policy.onShare(miner, SubmitOutcome.Share) shouldBe None
    // 3 of 4 invalid
    f.policy.onShare(miner, SubmitOutcome.Invalid) shouldBe Some(AbuseAction.Throttle)
  }

  "The stale ratio" should "strike an address whose submits are mostly stale, judged with the invalid ratio" taggedAs UnitTest in {
    val f = new Fixture(AbuseSettings(checkAfterShares = 4, staleRatio = 0.5))
    // 2 of 4 stale: not above
    Seq(SubmitOutcome.Stale, SubmitOutcome.Stale, SubmitOutcome.Share, SubmitOutcome.Share)
      .flatMap(f.policy.onShare(miner, _)) shouldBe empty
    // 3 of 4 stale
    Seq(SubmitOutcome.Stale, SubmitOutcome.Stale, SubmitOutcome.Stale, SubmitOutcome.Share)
      .flatMap(f.policy.onShare(miner, _)) shouldBe Seq(AbuseAction.Throttle)
  }

  it should "strike at most once a window, so a farm a job lag or a reorg hits is throttled and never banned" taggedAs UnitTest in {
    val f = new Fixture()
    // a fast farm behind one address: a reorg burst of mostly stale rounds, and rounds of invalid ones, in seconds
    val burst = (1 to 50).flatMap { _ =>
      val stale = (1 to 20).flatMap(_ => f.policy.onShare(farm, SubmitOutcome.Stale)) ++
        (1 to 10).flatMap(_ => f.policy.onShare(farm, SubmitOutcome.Share))
      f.advance(100.millis)
      stale ++ f.shares(farm, 30, 30)
    }
    burst shouldBe Seq(AbuseAction.Throttle)
    f.policy.bannedIp(farm) shouldBe None
    // a window on, the ratios may strike again: a throttle again, the strikes having lapsed
    f.advance(10.minutes)
    f.shares(farm, 30, 30) shouldBe Seq(AbuseAction.Throttle)
    f.policy.bannedIp(farm) shouldBe None
  }

  it should "strike again an address still throttled and over at every judgement for half a window" taggedAs UnitTest in {
    val f = new Fixture()
    // a persistent abuser: 90 % invalid, some valid shares among them, all the time
    f.shares(miner, 30, 27) shouldBe Seq(AbuseAction.Throttle)
    f.advance(4.minutes)
    f.shares(miner, 30, 27) shouldBe empty // under half a window since the ratio strike
    f.advance(1.minute)
    f.shares(miner, 30, 27) shouldBe Seq(AbuseAction.Disconnect)
    f.advance(5.minutes)
    f.shares(miner, 30, 27) shouldBe Seq(AbuseAction.Ban)
  }

  it should "not strike again an address whose ratio was over once and then under: a one-off burst" taggedAs UnitTest in {
    val f = new Fixture()
    f.shares(farm, 30, 30) shouldBe Seq(AbuseAction.Throttle)
    f.shares(farm, 30, 0) shouldBe empty // the farm is back to normal
    f.advance(5.minutes)
    f.policy.throttled(farm) shouldBe true
    f.shares(farm, 30, 30) shouldBe empty // over again, but not at every judgement since the strike
    f.policy.bannedIp(farm) shouldBe None
  }

  it should "judge invalid submits against verified ones only, so stale submits cannot dilute it" taggedAs UnitTest in {
    val f = new Fixture(AbuseSettings(checkAfterShares = 4, invalidRatio = 0.5, staleRatio = 1.0))
    // many stale submits, then 3 invalid of 4 verified: struck though stale ones are most of the submits
    (1 to 100).flatMap(_ => f.policy.onShare(miner, SubmitOutcome.Stale)) shouldBe empty
    Seq(SubmitOutcome.Invalid, SubmitOutcome.Invalid, SubmitOutcome.Share, SubmitOutcome.Invalid)
      .flatMap(f.policy.onShare(miner, _)) shouldBe Seq(AbuseAction.Throttle)
  }

  "Strikes" should "escalate throttle, disconnect, ban, and the ban expire after ban-duration" taggedAs UnitTest in {
    val f = new Fixture()
    // a ratio strike, then two sessions closed for invalid submits in a row
    val strikes = Seq(f.shares(miner, 30, 30), f.policy.onInvalidRun(miner).toSeq, f.policy.onInvalidRun(miner).toSeq)
    strikes shouldBe Seq(Seq(AbuseAction.Throttle), Seq(AbuseAction.Disconnect), Seq(AbuseAction.Ban))
    f.actions shouldBe Seq(AbuseAction.Throttle, AbuseAction.Disconnect, AbuseAction.Ban)
    val ban = f.policy.bannedIp(miner).getOrElse(fail("not banned"))
    ban.key shouldBe BanKey.Ip(miner)
    ban.admin shouldBe false
    f.policy.banCount("ip") shouldBe 1
    f.advance(30.minutes - 1.milli)
    f.policy.bannedIp(miner) shouldBe defined
    f.advance(1.milli)
    f.policy.bannedIp(miner) shouldBe None
    f.policy.banCount("ip") shouldBe 0
    // its strikes went with the ban: the next one throttles again
    f.shares(miner, 30, 30) shouldBe Seq(AbuseAction.Throttle)
  }

  it should "start again from a throttle once `window` passes without one, and the throttle end with the window" taggedAs UnitTest in {
    val f = new Fixture()
    f.shares(miner, 30, 30) shouldBe Seq(AbuseAction.Throttle)
    f.advance(10.minutes)
    f.policy.throttled(miner) shouldBe false
    f.shares(miner, 30, 30) shouldBe Seq(AbuseAction.Throttle)
  }

  it should "be kept per address: another address is not touched" taggedAs UnitTest in {
    val f = new Fixture()
    (1 to 3).foreach(_ => f.policy.onInvalidRun(miner))
    f.policy.bannedIp(miner) shouldBe defined
    f.policy.bannedIp(farm) shouldBe None
    f.policy.throttled(farm) shouldBe false
  }

  "Malformed requests" should "strike an address at malformed-limit, over all its connections, within the window" taggedAs UnitTest in {
    val f = new Fixture()
    (1 to 4).flatMap(_ => f.policy.onMalformed(miner)) shouldBe empty
    f.policy.onMalformed(miner) shouldBe Some(AbuseAction.Throttle)
    // the count started again; 4 more and the window passes: nothing
    (1 to 4).flatMap(_ => f.policy.onMalformed(miner)) shouldBe empty
    f.advance(10.minutes)
    f.policy.onMalformed(miner) shouldBe None
  }

  it should "not be forgiven by an accepted share: the address's count ends with the window only" taggedAs UnitTest in {
    val f = new Fixture()
    (1 to 4).foreach(_ => f.policy.onMalformed(miner))
    // a share on one connection between bursts of junk on others does not clear the address
    f.policy.onShare(miner, SubmitOutcome.Block) shouldBe None
    f.policy.onMalformed(miner) shouldBe Some(AbuseAction.Throttle)
    (1 to 4).foreach(_ => f.policy.onAuthorizeFailure(miner))
    f.policy.onShare(miner, SubmitOutcome.Share) shouldBe None
    (1 to 5).flatMap(_ => f.policy.onAuthorizeFailure(miner)) shouldBe empty
    f.policy.onAuthorizeFailure(miner) shouldBe Some(AbuseAction.Disconnect)
  }

  "Authorize failures" should "strike an address at authorize-failure-limit, then disconnect, then ban" taggedAs UnitTest in {
    val f = new Fixture(AbuseSettings(authorizeFailureLimit = 3))
    def round() = (1 to 3).flatMap(_ => f.policy.onAuthorizeFailure(miner))
    Seq(round(), round(), round()) shouldBe Seq(
      Seq(AbuseAction.Throttle),
      Seq(AbuseAction.Disconnect),
      Seq(AbuseAction.Ban)
    )
    f.policy.bannedIp(miner) shouldBe defined
  }

  "Connections refused at max-connections-per-ip" should "strike an address at connection-refusal-limit" taggedAs UnitTest in {
    val f = new Fixture(AbuseSettings(connectionRefusalLimit = 2))
    f.policy.onConnectionRefused(miner) shouldBe None
    f.policy.onConnectionRefused(miner) shouldBe Some(AbuseAction.Throttle)
  }

  "A session closed for invalid submits in a row" should "strike its address at once" taggedAs UnitTest in {
    val f = new Fixture()
    f.policy.onInvalidRun(miner) shouldBe Some(AbuseAction.Throttle)
    f.policy.onInvalidRun(miner) shouldBe Some(AbuseAction.Disconnect)
    f.policy.onInvalidRun(miner) shouldBe Some(AbuseAction.Ban)
  }

  "A flood" should "strike an address at once, as an invalid run does" taggedAs UnitTest in {
    val f = new Fixture()
    f.policy.onFlood(miner) shouldBe Some(AbuseAction.Throttle)
    f.policy.onFlood(miner) shouldBe Some(AbuseAction.Disconnect)
  }

  "Busy answers" should "throttle at busy-limit and never disconnect or ban: they are the server's capacity" taggedAs UnitTest in {
    val f = new Fixture(AbuseSettings(busyLimit = 3))
    val actions = (1 to 30).flatMap(_ => f.policy.onShare(miner, SubmitOutcome.Busy))
    actions should have size 10
    actions.distinct shouldBe Seq(AbuseAction.Throttle)
    f.policy.throttled(miner) shouldBe true
    f.policy.bannedIp(miner) shouldBe None
  }

  "A whitelisted address" should "be disconnected, never banned, by its strikes" taggedAs UnitTest in {
    val whitelist = Seq(Cidr.parse("198.51.100.0/24").fold(fail(_), identity))
    val f = new Fixture(AbuseSettings(whitelist = whitelist))
    f.policy.whitelisted(farm) shouldBe true
    val strikes = (1 to 5).map(_ => f.policy.onInvalidRun(farm).toSeq)
    strikes shouldBe Seq(Seq(AbuseAction.Throttle)) ++ Seq.fill(4)(Seq(AbuseAction.Disconnect))
    f.policy.bannedIp(farm) shouldBe None
    f.actions should not contain AbuseAction.Ban
  }

  it should "still have its submits judged: it is exempt from bans, not from verification" taggedAs UnitTest in {
    val whitelist = Seq(Cidr.parse("198.51.100.0/24").fold(fail(_), identity))
    val f = new Fixture(AbuseSettings(whitelist = whitelist))
    // its invalid submits are scored like any other address's (the validator judged them; the policy counts them)
    f.shares(farm, 30, 30) shouldBe Seq(AbuseAction.Throttle)
    f.policy.throttled(farm) shouldBe true
  }

  it should "be banned by the operator: an explicit act" taggedAs UnitTest in {
    val whitelist = Seq(Cidr.parse("198.51.100.0/24").fold(fail(_), identity))
    val f = new Fixture(AbuseSettings(whitelist = whitelist))
    f.policy.ban(BanKey.Ip(farm), 1.hour, "operator")
    f.policy.bannedIp(farm).map(_.admin) shouldBe Some(true)
  }

  "A login" should "never be banned automatically, and be refused at login while the operator bans it" taggedAs UnitTest in {
    val f = new Fixture()
    (1 to 3).foreach(_ => f.policy.onInvalidRun(miner))
    f.policy.banCount("login") shouldBe 0
    f.policy.admitLogin(farm, login) shouldBe None
    f.policy.ban(BanKey.Login(login), 10.minutes, "spam")
    // a fixed message: the operator's reason is logged, never sent to the miner
    f.policy.admitLogin(farm, login).map(e => (e.code, e.message)) shouldBe Some((24, AbusePolicy.LoginBanned))
    f.policy.banCount("login") shouldBe 1
    f.policy.unban(BanKey.Login(login)) shouldBe true
    f.policy.unban(BanKey.Login(login)) shouldBe false
    f.policy.admitLogin(farm, login) shouldBe None
  }

  "A ban" should "close the connections open that it covers, by address or by login" taggedAs UnitTest in {
    val f = new Fixture()
    val kicked = mutable.Buffer.empty[String]
    f.policy.register(miner, () => None, _ => kicked += "miner")
    f.policy.register(farm, () => Some(login), _ => kicked += "farm")
    val other = f.policy.register(farm, () => None, _ => kicked += "other")
    f.policy.ban(BanKey.Login(login), 1.minute, "x")
    kicked shouldBe Seq("farm")
    f.policy.unregister(other)
    (1 to 3).foreach(_ => f.policy.onInvalidRun(miner)) // an automatic ban
    kicked shouldBe Seq("farm", "miner")
  }

  it should "close a connection whose login was admitted and not yet reported, when the login is banned" taggedAs UnitTest in {
    val f = new Fixture()
    val kicked = mutable.Buffer.empty[String]
    // the session has not reported its login (it is between the admission and its Authorized)
    val l = f.policy.register(farm, () => None, _ => kicked += "farm")
    f.policy.admitLogin(l, login) shouldBe None
    f.policy.ban(BanKey.Login(login), 1.minute, "x")
    kicked shouldBe Seq("farm")
  }

  "Logins from one address" should "be capped at max-coinbases-per-ip distinct addresses, except for the whitelist" taggedAs UnitTest in {
    val whitelist = Seq(Cidr.parse("198.51.100.7").fold(fail(_), identity))
    val f = new Fixture(AbuseSettings(maxCoinbasesPerIp = 2, whitelist = whitelist))
    val a = Address(0xa); val b = Address(0xb); val c = Address(0xc)
    f.policy.register(miner, () => Some(a), _ => ())
    f.policy.register(miner, () => Some(b), _ => ())
    f.policy.admitLogin(miner, a) shouldBe None // one it has
    f.policy.admitLogin(miner, c).map(_.code) shouldBe Some(27)
    f.policy.register(farm, () => Some(a), _ => ())
    f.policy.register(farm, () => Some(b), _ => ())
    f.policy.admitLogin(farm, c) shouldBe None
  }

  it should "count a login admitted and not yet reported, so two at once cannot both take the last place" taggedAs UnitTest in {
    val f = new Fixture(AbuseSettings(maxCoinbasesPerIp = 2))
    val a = Address(0xa); val b = Address(0xb); val c = Address(0xc)
    val first = f.policy.register(miner, () => None, _ => ())
    val second = f.policy.register(miner, () => None, _ => ())
    val third = f.policy.register(miner, () => None, _ => ())
    f.policy.admitLogin(first, a) shouldBe None
    f.policy.admitLogin(second, b) shouldBe None
    // neither session has reported its login yet: both still hold their place
    f.policy.admitLogin(third, c).map(_.code) shouldBe Some(27)
    // a session that changes its login holds the new one in place of the old
    f.policy.admitLogin(second, c) shouldBe None
    f.policy.admitLogin(third, b).map(_.code) shouldBe Some(27)
    // a connection that ends, or logs out, gives its place up
    f.policy.unregister(first)
    f.policy.admitLogin(third, b) shouldBe None
    f.policy.loggedOut(second, a) // not its login: nothing given up
    f.policy.admitLogin(first, a).map(_.code) shouldBe Some(27)
    f.policy.loggedOut(second, c)
    f.policy.admitLogin(first, a) shouldBe None
  }

  "An operator's ban" should "never be replaced or shortened by an automatic ban of the same address" taggedAs UnitTest in {
    val f = new Fixture()
    f.policy.ban(BanKey.Ip(miner), 2.hours, "operator")
    (1 to 3).foreach(_ => f.policy.onInvalidRun(miner)) // an automatic ban of 30 minutes
    f.policy.bannedIp(miner).map(e => (e.admin, e.reason)) shouldBe Some((true, "operator"))
    f.advance(1.hour)
    f.policy.bannedIp(miner).map(_.admin) shouldBe Some(true)
    f.policy.bans.map(_.key) shouldBe Seq(BanKey.Ip(miner))
    f.policy.banCount("ip") shouldBe 1
    f.advance(1.hour)
    f.policy.bannedIp(miner) shouldBe None
  }

  it should "not be forgotten for room, as the policy's own bans are" taggedAs UnitTest in {
    val f = new Fixture(AbuseSettings(maxTracked = 2))
    f.policy.ban(BanKey.Ip(miner), 1.hour, "operator")
    // more automatic bans than the tables hold
    val others = (1 to 4).map(i => InetAddress.getByName(s"198.51.100.${i + 10}"))
    others.foreach(ip => (1 to 3).foreach(_ => f.policy.onInvalidRun(ip)))
    f.policy.bannedIp(miner).map(_.admin) shouldBe Some(true)
    f.policy.bannedIp(others.head) shouldBe None // forgotten for room
    f.policy.bannedIp(others.last) shouldBe defined
    f.policy.banCount("ip") shouldBe 3
  }

  it should "be refused past max-admin-bans keys, expired bans purged first" taggedAs UnitTest in {
    val f = new Fixture()
    val policy = new AbusePolicy(AbuseSettings(), () => f.clock.get(), _ => (), maxAdminBans = 3)
    AbusePolicy.MaxAdminBans shouldBe 100000
    (1 to 3).foreach(i => policy.ban(BanKey.Login(Address(i)), 1.minute, "x"))
    policy.tryBan(BanKey.Ip(miner), 1.hour, "one more") shouldBe a[Left[?, ?]]
    // the same key again is a replacement, not one more
    policy.tryBan(BanKey.Login(Address(1)), 1.hour, "again") shouldBe a[Right[?, ?]]
    f.advance(1.minute)
    policy.tryBan(BanKey.Ip(miner), 1.hour, "now room") shouldBe a[Right[?, ?]]
  }

  it should "replace the policy's ban of the same address: the operator's duration holds" taggedAs UnitTest in {
    val f = new Fixture()
    (1 to 3).foreach(_ => f.policy.onInvalidRun(miner)) // banned for 30 minutes
    f.policy.ban(BanKey.Ip(miner), 1.minute, "lifted early")
    f.advance(1.minute)
    f.policy.bannedIp(miner) shouldBe None
  }

  "The tables" should "hold at most max-tracked addresses" taggedAs UnitTest in {
    val f = new Fixture(AbuseSettings(maxTracked = 3, connectionRefusalLimit = 2))
    val addresses = (1 to 4).map(i => InetAddress.getByName(s"192.0.2.$i"))
    addresses.foreach(f.policy.onConnectionRefused)
    // the first was forgotten: its next refusal is its first again
    f.policy.onConnectionRefused(addresses.head) shouldBe None
    f.policy.onConnectionRefused(addresses.last) shouldBe Some(AbuseAction.Throttle)
  }

  "An IPv6 client" should "be scored and banned by its /64, so it cannot start afresh from another address in it" taggedAs UnitTest in {
    val f = new Fixture()
    val one = InetAddress.getByName("2001:db8:1:2::10")
    val other = InetAddress.getByName("2001:db8:1:2:ffff::99")
    val elsewhere = InetAddress.getByName("2001:db8:1:3::10")
    f.shares(one, 30, 30) shouldBe Seq(AbuseAction.Throttle)
    f.policy.throttled(other) shouldBe true
    f.policy.onInvalidRun(other) shouldBe Some(AbuseAction.Disconnect)
    f.policy.onInvalidRun(one) shouldBe Some(AbuseAction.Ban)
    f.policy.bannedIp(other) shouldBe defined
    f.policy.bannedIp(elsewhere) shouldBe None
    // an operator's ban of one address bans its /64 too, and its unban lifts it
    f.policy.ban(BanKey.Ip(elsewhere), 1.minute, "x")
    f.policy.bannedIp(InetAddress.getByName("2001:db8:1:3::abcd")) shouldBe defined
    f.policy.unban(BanKey.Ip(InetAddress.getByName("2001:db8:1:3::1"))) shouldBe true
  }

  "A ban key" should "parse ip: and login: keys, canonically and never resolving a name" taggedAs UnitTest in {
    BanKey.parse("ip:192.0.2.10") shouldBe Right(BanKey.Ip(miner))
    BanKey.parse("ip:2001:db8::1").map(_.toString) shouldBe Right("ip:2001:db8:0:0:0:0:0:1")
    BanKey.parse(s"login:${login.toString}") shouldBe Right(BanKey.Login(login))
    BanKey.parse("ip:example.org") shouldBe a[Left[?, ?]]
    BanKey.parse("login:0x1234") shouldBe a[Left[?, ?]]
    BanKey.parse("peer:x") shouldBe a[Left[?, ?]]
  }

  "A CIDR block" should "match the addresses within its prefix only" taggedAs UnitTest in {
    val block = Cidr.parse("198.51.100.0/25").fold(fail(_), identity)
    block.contains(InetAddress.getByName("198.51.100.127")) shouldBe true
    block.contains(InetAddress.getByName("198.51.100.128")) shouldBe false
    block.contains(InetAddress.getByName("2001:db8::1")) shouldBe false
    Cidr.parse("198.51.100.0/33") shouldBe a[Left[?, ?]]
    Cidr.parse("farm.example/24") shouldBe a[Left[?, ?]]
    Cidr.parse("2001:db8::/32").map(_.contains(InetAddress.getByName("2001:db8:ffff::1"))) shouldBe Right(true)
  }
