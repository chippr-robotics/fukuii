package com.chipprbots.ethereum.jsonrpc

import org.apache.pekko.actor.testkit.typed.scaladsl.ActorTestKit

import cats.effect.unsafe.IORuntime

import scala.concurrent.duration.*

import org.json4s.JsonAST.*
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.AdminJsonMethodsImplicits.given
import com.chipprbots.ethereum.jsonrpc.AdminService.*
import com.chipprbots.ethereum.network.BlockedIPRegistry
import com.chipprbots.ethereum.stratum.AbusePolicy
import com.chipprbots.ethereum.stratum.AbuseSettings
import com.chipprbots.ethereum.stratum.StratumConfig
import com.chipprbots.ethereum.stratum.StratumPool
import com.chipprbots.ethereum.stratum.WorkerStats
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.Config

/** Spec 031 S8 (T081, `contracts/pool-rpc.md`): `admin_stratumKick [sessionId]` closes one session as a ban closes it,
  * `admin_stratumDrain []` refuses new connections until `admin_stratumResume []`; each answers whether it changed
  * anything, and `-32052 stratum disabled` on a node with stratum off.
  */
class AdminStratumControlSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  private val testKit = ActorTestKit()
  given org.apache.pekko.actor.typed.Scheduler = testKit.scheduler
  given IORuntime = IORuntime.global
  override protected def afterAll(): Unit = testKit.shutdownTestKit()

  private def service(
      pool: Option[StratumPool],
      fence: com.chipprbots.ethereum.utils.FenceState = com.chipprbots.ethereum.utils.FenceState.Never
  ): AdminService =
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
      stratumAbuse = pool.map(_.abuse),
      stratumPool = pool,
      fence = fence
    )

  private def pool(): StratumPool =
    new StratumPool(
      StratumConfig.Defaults.copy(enabled = true),
      new WorkerStats(1.hour),
      new AbusePolicy(AbuseSettings())
    )

  private val sessionId = "0123456789abcdef0123456789abcdef"

  "admin_stratumKick" should "close the session it names, and answer false for one not open" taggedAs UnitTest in {
    val p = pool()
    var kicked = Vector.empty[String]
    p.abuse.register(java.net.InetAddress.getByName("192.0.2.10"), () => None, why => kicked :+= why, sessionId)
    val admin = service(Some(p))
    admin.stratumKick(AdminStratumKickRequest(sessionId)).unsafeRunSync() shouldBe Right(AdminStratumKickResponse(true))
    kicked shouldBe Vector("kicked by the operator")
    admin.stratumKick(AdminStratumKickRequest("f" * 32)).unsafeRunSync() shouldBe Right(AdminStratumKickResponse(false))
  }

  it should "refuse an id that is not 32 lower-case hex digits as invalid params" taggedAs UnitTest in {
    val admin = service(Some(pool()))
    Seq("", "abc", "0x" + "a" * 30, "A" * 32, "g" * 32).foreach { id =>
      admin.stratumKick(AdminStratumKickRequest(id)).unsafeRunSync().left.map(_.code) shouldBe Left(-32602)
    }
  }

  // spec 023 S5b-2: the fence stopped the stratum server and the unfence starts it again; neither flag moves between
  "admin_stratumDrain and admin_stratumResume" should "answer -32021 while the node is fenced, changing nothing, and act after the unfence (S5b-2)" taggedAs UnitTest in {
    val p = pool()
    val fence = new com.chipprbots.ethereum.utils.FenceSignal
    val admin = service(Some(p), fence)
    fence.raise() shouldBe true
    admin.stratumDrain(AdminStratumDrainRequest()).unsafeRunSync() shouldBe Left(JsonRpcError.IngestFenced)
    p.isDraining shouldBe false
    admin.stratumResume(AdminStratumResumeRequest()).unsafeRunSync() shouldBe Left(JsonRpcError.IngestFenced)
    // a node with stratum off says so, fenced or not
    service(None, fence).stratumDrain(AdminStratumDrainRequest()).unsafeRunSync().left.map(_.code) shouldBe Left(-32052)
    fence.lower() shouldBe true
    admin.stratumDrain(AdminStratumDrainRequest()).unsafeRunSync() shouldBe Right(AdminStratumDrainResponse(true))
    p.isDraining shouldBe true
  }

  it should "drain and resume the pool, each answering whether it changed" taggedAs UnitTest in {
    val p = pool()
    val admin = service(Some(p))
    admin.stratumDrain(AdminStratumDrainRequest()).unsafeRunSync() shouldBe Right(AdminStratumDrainResponse(true))
    p.isDraining shouldBe true
    admin.stratumDrain(AdminStratumDrainRequest()).unsafeRunSync() shouldBe Right(AdminStratumDrainResponse(false))
    admin.stratumResume(AdminStratumResumeRequest()).unsafeRunSync() shouldBe Right(AdminStratumResumeResponse(true))
    p.isDraining shouldBe false
    admin.stratumResume(AdminStratumResumeRequest()).unsafeRunSync() shouldBe Right(AdminStratumResumeResponse(false))
  }

  "Every control" should "answer -32052 stratum disabled with stratum off" taggedAs UnitTest in {
    val admin = service(None)
    admin.stratumKick(AdminStratumKickRequest(sessionId)).unsafeRunSync() shouldBe Left(StratumDisabled)
    admin.stratumDrain(AdminStratumDrainRequest()).unsafeRunSync() shouldBe Left(StratumDisabled)
    admin.stratumResume(AdminStratumResumeRequest()).unsafeRunSync() shouldBe Left(StratumDisabled)
  }

  "The codecs" should "take [sessionId], [] and [], and name the param of a wrong shape" taggedAs UnitTest in {
    admin_stratumKick.decodeJson(Some(JArray(List(JString(sessionId))))) shouldBe Right(
      AdminStratumKickRequest(sessionId)
    )
    admin_stratumKick.decodeJson(Some(JArray(List(JInt(1))))).left.map(_.message) shouldBe Left(
      "sessionId must be a string"
    )
    admin_stratumKick.decodeJson(Some(JArray(Nil))).isLeft shouldBe true
    admin_stratumDrain.decodeJson(Some(JArray(Nil))) shouldBe Right(AdminStratumDrainRequest())
    admin_stratumResume.decodeJson(None) shouldBe Right(AdminStratumResumeRequest())
    admin_stratumKick.encodeJson(AdminStratumKickResponse(false)) shouldBe JBool(false)
    admin_stratumDrain.encodeJson(AdminStratumDrainResponse(true)) shouldBe JBool(true)
  }

  // spec 023 S5b-4 (B-824): no new chain import starts while the node is fenced; the importer is not reached
  "admin_importChain" should "answer -32021 while the node is fenced, before it reads the sync status" taggedAs UnitTest in {
    val fence = new com.chipprbots.ethereum.utils.FenceSignal
    val admin = service(None, fence)
    fence.raise() shouldBe true
    admin.importChain(AdminImportChainRequest("/nonexistent.rlp")).unsafeRunSync() shouldBe Left(
      JsonRpcError.IngestFenced
    )
  }
