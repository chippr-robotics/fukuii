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

  it should "count low-difficulty and duplicate submits as invalid, and stale and busy as neither" taggedAs UnitTest in {
    val f = new Fixture(AbuseSettings(checkAfterShares = 4, invalidRatio = 0.5))
    Seq(SubmitOutcome.Stale, SubmitOutcome.Busy, SubmitOutcome.Stale).flatMap(f.policy.onShare(miner, _)) shouldBe empty
    f.policy.onShare(miner, SubmitOutcome.LowDifficulty) shouldBe None
    f.policy.onShare(miner, SubmitOutcome.Duplicate) shouldBe None
    f.policy.onShare(miner, SubmitOutcome.Share) shouldBe None
    // 3 of 4 invalid
    f.policy.onShare(miner, SubmitOutcome.Invalid) shouldBe Some(AbuseAction.Throttle)
  }

  "Strikes" should "escalate throttle, disconnect, ban, and the ban expire after ban-duration" taggedAs UnitTest in {
    val f = new Fixture()
    val strikes = (1 to 3).map(_ => f.shares(miner, 30, 30))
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
    (1 to 3).foreach(_ => f.shares(miner, 30, 30))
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

  it should "be forgiven by an accepted share, as a session's count is (S3)" taggedAs UnitTest in {
    val f = new Fixture()
    (1 to 4).foreach(_ => f.policy.onMalformed(miner))
    f.policy.onShare(miner, SubmitOutcome.Block) shouldBe None
    (1 to 4).flatMap(_ => f.policy.onMalformed(miner)) shouldBe empty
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
    val strikes = (1 to 5).map(_ => f.shares(farm, 30, 30))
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
    (1 to 3).foreach(_ => f.shares(miner, 30, 30))
    f.policy.banCount("login") shouldBe 0
    f.policy.admitLogin(farm, login) shouldBe None
    f.policy.ban(BanKey.Login(login), 10.minutes, "spam")
    f.policy.admitLogin(farm, login).map(_.code) shouldBe Some(24)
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
    (1 to 3).foreach(_ => f.shares(miner, 30, 30)) // an automatic ban
    kicked shouldBe Seq("farm", "miner")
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
    f.shares(other, 30, 30) shouldBe Seq(AbuseAction.Disconnect)
    f.shares(one, 30, 30) shouldBe Seq(AbuseAction.Ban)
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
