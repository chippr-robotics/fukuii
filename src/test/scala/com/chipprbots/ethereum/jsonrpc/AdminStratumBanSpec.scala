package com.chipprbots.ethereum.jsonrpc

import java.net.InetAddress

import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.jsonrpc.AdminJsonMethodsImplicits.given
import com.chipprbots.ethereum.jsonrpc.AdminService.*
import com.chipprbots.ethereum.network.BlockedIPRegistry
import com.chipprbots.ethereum.stratum.AbusePolicy
import com.chipprbots.ethereum.stratum.AbuseSettings
import com.chipprbots.ethereum.stratum.BanKey
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config

/** Spec 031 S6 (T062, `contracts/pool-rpc.md`): `admin_stratumBan [key, durationSeconds, reason?]` and
  * `admin_stratumUnban [key]` edit the ban list the stratum server enforces; a bad key or duration is invalid params;
  * on a node with stratum off both answer `-32052 stratum disabled`.
  */
class AdminStratumBanSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  private val testKit = ActorTestKit()
  given org.apache.pekko.actor.typed.Scheduler = testKit.scheduler
  given IORuntime = IORuntime.global
  override protected def afterAll(): Unit = testKit.shutdownTestKit()

  private val miner = InetAddress.getByName("192.0.2.10")
  private val login = Address("0x00000000000000000000000000000000000c0ffe")

  private def service(abuse: Option[AbusePolicy]): AdminService =
    new AdminService(
      new java.util.concurrent.atomic.AtomicReference(null),
      null,
      null,
      Config.blockchains.blockchainConfig,
      5.seconds,
      "/tmp",
      new BlockedIPRegistry(Set.empty),
      null,
      () => cats.effect.IO.pure(com.chipprbots.ethereum.blockchain.sync.SyncProtocol.Status.NotSyncing),
      stratumAbuse = abuse
    )

  "admin_stratumBan" should "ban an ip: or login: key for its duration, and admin_stratumUnban lift it" taggedAs UnitTest in {
    val abuse = new AbusePolicy(AbuseSettings())
    val admin = service(Some(abuse))
    admin.stratumBan(AdminStratumBanRequest("ip:192.0.2.10", 600, Some("flood"))).unsafeRunSync() shouldBe
      Right(AdminStratumBanResponse(true))
    val ban = abuse.bannedIp(miner).getOrElse(fail("not banned"))
    (ban.reason, ban.admin) shouldBe ("flood", true)
    admin.stratumBan(AdminStratumBanRequest(s"login:${login.toString}", 60, None)).unsafeRunSync() shouldBe
      Right(AdminStratumBanResponse(true))
    abuse.banOf(BanKey.Login(login)).map(_.reason) shouldBe Some("operator")
    admin.stratumUnban(AdminStratumUnbanRequest("ip:192.0.2.10")).unsafeRunSync() shouldBe
      Right(AdminStratumUnbanResponse(true))
    abuse.bannedIp(miner) shouldBe None
    // nothing to lift
    admin.stratumUnban(AdminStratumUnbanRequest("ip:192.0.2.10")).unsafeRunSync() shouldBe
      Right(AdminStratumUnbanResponse(false))
  }

  it should "refuse a bad key or a duration out of 1 s to 30 days as invalid params" taggedAs UnitTest in {
    val admin = service(Some(new AbusePolicy(AbuseSettings())))
    def code(r: AdminStratumBanRequest) = admin.stratumBan(r).unsafeRunSync().left.map(_.code)
    code(AdminStratumBanRequest("ip:miner.example", 60, None)) shouldBe Left(-32602)
    code(AdminStratumBanRequest("login:0x12", 60, None)) shouldBe Left(-32602)
    code(AdminStratumBanRequest("192.0.2.10", 60, None)) shouldBe Left(-32602)
    code(AdminStratumBanRequest("ip:192.0.2.10", 0, None)) shouldBe Left(-32602)
    code(AdminStratumBanRequest("ip:192.0.2.10", MaxStratumBanSeconds + 1, None)) shouldBe Left(-32602)
    admin.stratumUnban(AdminStratumUnbanRequest("peer:x")).unsafeRunSync().left.map(_.code) shouldBe Left(-32602)
  }

  it should "answer -32053, a server-side limit, while the operator's ban table is full" taggedAs UnitTest in {
    val admin = service(Some(new AbusePolicy(AbuseSettings(), maxAdminBans = 1)))
    admin.stratumBan(AdminStratumBanRequest("ip:192.0.2.10", 60, None)).unsafeRunSync() shouldBe
      Right(AdminStratumBanResponse(true))
    val full = admin.stratumBan(AdminStratumBanRequest("ip:192.0.2.11", 60, None)).unsafeRunSync()
    full.left.map(_.code) shouldBe Left(StratumBanTableFull)
    StratumBanTableFull shouldBe -32053
  }

  it should "answer -32052 stratum disabled on a node whose stratum is off" taggedAs UnitTest in {
    val admin = service(None)
    admin.stratumBan(AdminStratumBanRequest("ip:192.0.2.10", 60, None)).unsafeRunSync() shouldBe Left(StratumDisabled)
    admin.stratumUnban(AdminStratumUnbanRequest("ip:192.0.2.10")).unsafeRunSync() shouldBe Left(StratumDisabled)
    StratumDisabled.code shouldBe -32052
  }

  "The admin_stratumBan params" should "decode [key, durationSeconds, reason?] and nothing else" taggedAs UnitTest in {
    val decoder = admin_stratumBan
    decoder.decodeJson(Some(JArray(List(JString("ip:192.0.2.10"), JInt(60))))) shouldBe
      Right(AdminStratumBanRequest("ip:192.0.2.10", 60, None))
    decoder.decodeJson(Some(JArray(List(JString("ip:192.0.2.10"), JInt(60), JString("why"))))) shouldBe
      Right(AdminStratumBanRequest("ip:192.0.2.10", 60, Some("why")))
    decoder.decodeJson(Some(JArray(List(JString("ip:192.0.2.10"))))) shouldBe a[Left[?, ?]]
    decoder.decodeJson(Some(JArray(List(JString("ip:192.0.2.10"), JString("60"))))) shouldBe a[Left[?, ?]]
    admin_stratumUnban.decodeJson(Some(JArray(List(JString("ip:192.0.2.10"))))) shouldBe
      Right(AdminStratumUnbanRequest("ip:192.0.2.10"))
    decoder.encodeJson(AdminStratumBanResponse(true)) shouldBe JBool(true)
  }

  it should "take a 0x hex duration and a null reason, and name the bad param in each -32602" taggedAs UnitTest in {
    val decoder = admin_stratumBan
    val key = JString("ip:192.0.2.10")
    decoder.decodeJson(Some(JArray(List(key, JString("0x3c"), JNull)))) shouldBe
      Right(AdminStratumBanRequest("ip:192.0.2.10", 60, None))
    def refused(params: List[JValue]): (Int, String) =
      decoder.decodeJson(Some(JArray(params))).left.map(e => (e.code, e.message)).swap.getOrElse(fail("decoded"))
    refused(List(key, JDouble(1.5))) should matchPattern {
      case (-32602, m: String) if m.contains("durationSeconds") =>
    }
    refused(List(key, JString("60"))) should matchPattern {
      case (-32602, m: String) if m.contains("durationSeconds") =>
    }
    refused(List(JInt(1), JInt(60))) should matchPattern { case (-32602, m: String) if m.contains("key") => }
    refused(List(key, JInt(60), JInt(7))) should matchPattern { case (-32602, m: String) if m.contains("reason") => }
    refused(List(key, JInt(60), JNull, JString("extra"))) should matchPattern {
      case (-32602, m: String) if m.contains("two or three") =>
    }
    admin_stratumUnban.decodeJson(Some(JArray(List(JInt(1))))).left.map(_.message).swap.getOrElse("") should
      include("key")
  }

  it should "pass a negative duration on, for the service to refuse naming durationSeconds" taggedAs UnitTest in {
    val request = admin_stratumBan.decodeJson(Some(JArray(List(JString("ip:192.0.2.10"), JInt(-5))))).toOption.get
    val answer = service(Some(new AbusePolicy(AbuseSettings()))).stratumBan(request).unsafeRunSync()
    answer.left.map(_.code) shouldBe Left(-32602)
    answer.left.map(_.message).swap.getOrElse("") should include("durationSeconds")
  }
