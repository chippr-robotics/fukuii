package com.chipprbots.ethereum.consensus.engine

import java.util.concurrent.ConcurrentLinkedQueue

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import scala.jdk.CollectionConverters.*

import org.json4s.JsonAST.JArray
import org.json4s.JsonAST.JInt
import org.json4s.JsonAST.JNull
import org.json4s.JsonAST.JObject
import org.json4s.JsonAST.JString
import org.json4s.JsonAST.JValue
import org.json4s.jvalue2monadic
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.testing.EngineTestChain
import com.chipprbots.ethereum.testing.Tags.*

/** The payload attributes of `engine_forkchoiceUpdatedV1..V4`, as JSON (B-1206).
  *
  * execution-apis (paris.md engine_forkchoiceUpdatedV1, points 7 and 8; cancun.md, amsterdam.md): the forkchoice state
  * is applied first; the attributes are judged after, and only when the head is VALID. Attributes that are not the
  * method's structure are -38003 "and MUST NOT roll back the forkchoice update"; attributes for the wrong fork are
  * -38005, by the same rule from V2 on (go-ethereum's `forkchoiceUpdated` verifies both after the update; EEST
  * `tests/reorg/test_payload_building_reorg.py` sends V3 at an Amsterdam timestamp and expects -38005 with the head
  * moved).
  *
  * fukuii read the attributes loosely and judged a malformed object before the update: a withdrawal that was not an
  * object was dropped (the block would be built from another list than the one sent), a missing quantity read as zero,
  * a timestamp from 2^63 on wrapped negative, attributes that were not an object at all were taken as absent, and
  * -38005 was answered with nothing applied.
  */
class EngineApiForkchoiceAttributesDecodeSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val CancunTs: Long = EngineTestChain.CancunTimestamp
  private val hash = "0x" + "11" * 32
  private val address = "0x" + "22" * 20

  private val InvalidAttributes = -38003
  private val UnsupportedFork = -38005

  /** Records each call and answers with a head of `status`; `skipped`: as the service answers a head it did not move to
    * (B-1208).
    */
  private class RecordingService(status: PayloadStatus, skipped: Boolean = false)
      extends EngineApiService(null, null, null, null, None)(using null, null):
    val calls = new ConcurrentLinkedQueue[(ForkChoiceState, Option[PayloadAttributes])]()
    override def forkchoiceUpdated(
        forkChoiceState: ForkChoiceState,
        payloadAttributes: Option[PayloadAttributes]
    ): IO[Either[String, ForkchoiceUpdatedResponse]] =
      calls.add((forkChoiceState, payloadAttributes))
      IO.pure(
        Right(
          ForkchoiceUpdatedResponse(
            PayloadStatusV1(status, latestValidHash = None),
            payloadId = payloadAttributes.map(_ => ByteString(Array.fill(8)(1.toByte))),
            updateSkipped = skipped
          )
        )
      )

  private val attributes: List[(String, JValue)] = List(
    "timestamp" -> JString("0x" + CancunTs.toHexString),
    "prevRandao" -> JString(hash),
    "suggestedFeeRecipient" -> JString(address),
    "withdrawals" -> JArray(Nil),
    "parentBeaconBlockRoot" -> JString(hash)
  )

  private val withdrawal: List[(String, JValue)] = List(
    "index" -> JString("0x1"),
    "validatorIndex" -> JString("0x2"),
    "address" -> JString(address),
    "amount" -> JString("0x3")
  )

  extension (fields: List[(String, JValue)])
    private def without(key: String): List[(String, JValue)] = fields.filterNot(_._1 == key)
    private def updated(key: String, value: JValue): List[(String, JValue)] = fields.without(key) :+ (key -> value)

  private val forkchoiceState: JObject =
    JObject("headBlockHash" -> JString(hash), "safeBlockHash" -> JString(hash), "finalizedBlockHash" -> JString(hash))

  private def send(
      attrs: JValue,
      version: Int = 3,
      status: PayloadStatus = PayloadStatus.Valid,
      skipped: Boolean = false
  ): (JsonRpcResponse, List[Option[PayloadAttributes]]) =
    val service = new RecordingService(status, skipped)
    val request = JsonRpcRequest(
      "2.0",
      s"engine_forkchoiceUpdatedV$version",
      Some(JArray(List(forkchoiceState, attrs))),
      Some(JInt(7))
    )
    val response = new EngineApiController(service, None, EngineTestChain.config).handleRequest(request).unsafeRunSync()
    (response, service.calls.asScala.toList.map(_._2))

  /** -38003 naming `key`, after the forkchoice state alone was applied. */
  private def refused(attrs: JValue, key: String, what: String, version: Int = 3): Unit =
    val (response, calls) = send(attrs, version)
    withClue(s"$what, error=${response.error}, result=${response.result}: ") {
      response.error.map(_.code) shouldBe Some(InvalidAttributes)
      response.error.map(_.message).getOrElse("") should include(key)
      response.id shouldBe JInt(7)
      calls shouldBe List(None)
    }

  "engine_forkchoiceUpdated's payload attributes" should {

    "reach the service with every field as sent" taggedAs (UnitTest, ConsensusTest) in {
      val (response, calls) = send(JObject(attributes.updated("withdrawals", JArray(List(JObject(withdrawal))))))
      response.error shouldBe None
      val attrs = calls match
        case List(Some(a)) => a
        case other         => fail(s"expected one call with attributes, got $other")
      attrs.timestamp shouldBe CancunTs
      attrs.prevRandao shouldBe ByteString(Array.fill(32)(0x11.toByte))
      attrs.suggestedFeeRecipient.bytes shouldBe ByteString(Array.fill(20)(0x22.toByte))
      attrs.parentBeaconBlockRoot shouldBe Some(ByteString(Array.fill(32)(0x11.toByte)))
      attrs.withdrawals.map(_.map(w => (w.index, w.validatorIndex, w.amount))) shouldBe
        Some(Seq((BigInt(1), BigInt(2), BigInt(3))))
    }

    "take null attributes as none" taggedAs (UnitTest, ConsensusTest) in {
      val (response, calls) = send(JNull)
      response.error shouldBe None
      calls shouldBe List(None)
    }

    "refuse a required field that is absent or null, after applying the state" taggedAs (UnitTest, ConsensusTest) in {
      Seq("timestamp", "prevRandao", "suggestedFeeRecipient").foreach { key =>
        refused(JObject(attributes.without(key)), key, s"$key absent")
        refused(JObject(attributes.updated(key, JNull)), key, s"$key null")
      }
    }

    "refuse a field that is not of its type" taggedAs (UnitTest, ConsensusTest) in {
      val bad: Seq[(String, JValue)] = Seq(
        "timestamp" -> JString("0x01"),
        "timestamp" -> JString("0x"),
        "timestamp" -> JInt(1),
        "timestamp" -> JString("0x8" + "0" * 15), // 2^63: it would read as negative
        "prevRandao" -> JString("0x" + "11" * 31),
        "prevRandao" -> JString("11" * 32),
        "suggestedFeeRecipient" -> JString("0x" + "22" * 19),
        "parentBeaconBlockRoot" -> JString("0x" + "11" * 31),
        "parentBeaconBlockRoot" -> JInt(0),
        "withdrawals" -> JString("0x")
      )
      bad.foreach { case (key, value) => refused(JObject(attributes.updated(key, value)), key, s"$key $value") }
    }

    "refuse withdrawals that are not a list of withdrawal objects" taggedAs (UnitTest, ConsensusTest) in {
      Seq[JValue](
        JArray(List(JNull)),
        JArray(List(JObject(withdrawal), JInt(1))),
        JArray(List(JObject(withdrawal.without("amount")))),
        JArray(List(JObject(withdrawal.updated("index", JString("0x01")))))
      ).foreach(bad => refused(JObject(attributes.updated("withdrawals", bad)), "withdrawals", s"withdrawals $bad"))
    }

    "refuse attributes that are not an object" taggedAs (UnitTest, ConsensusTest) in {
      Seq[JValue](JString("0x"), JArray(Nil), JInt(1)).foreach(bad => refused(bad, "payload attributes", s"$bad"))
    }

    "answer with the head's own status when it is not VALID, whatever the attributes" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val malformed: Seq[JValue] = Seq(
        JObject(attributes.without("timestamp")),
        JObject(attributes.updated("withdrawals", JArray(List(JNull)))),
        JString("0x"),
        // well-formed, for the wrong fork
        JObject(attributes.updated("timestamp", JString("0x1")))
      )
      malformed.foreach { attrs =>
        val (response, calls) = send(attrs, status = PayloadStatus.Syncing)
        withClue(s"$attrs, error=${response.error}: ") {
          response.error shouldBe None
          response.result.map(_ \ "payloadStatus" \ "status") shouldBe Some(JString("SYNCING"))
          response.result.map(_ \ "payloadId") shouldBe Some(JNull)
          calls shouldBe List(None)
        }
      }
    }

    "answer -38005 for the wrong fork after applying the state, from V2 on" taggedAs (UnitTest, ConsensusTest) in {
      // V2 and V3 with attributes that are their structure, at a timestamp outside their window
      val v2 = JObject(attributes.without("parentBeaconBlockRoot"))
      val preCancun = JObject(attributes.updated("timestamp", JString("0x1")))
      Seq(2 -> v2, 3 -> preCancun).foreach { case (version, attrs) =>
        val (response, calls) = send(attrs, version)
        withClue(s"V$version, error=${response.error}: ") {
          response.error.map(_.code) shouldBe Some(UnsupportedFork)
          calls shouldBe List(None)
        }
      }
    }

    "answer V1's own refusals with nothing applied" taggedAs (UnitTest, ConsensusTest) in {
      val v1 = attributes.without("withdrawals").without("parentBeaconBlockRoot")
      // V1 from Shanghai on: -38005, and the state is not applied (a V1 payload could not be served)
      val (shanghai, shanghaiCalls) = send(JObject(v1), version = 1)
      shanghai.error.map(_.code) shouldBe Some(UnsupportedFork)
      shanghaiCalls shouldBe Nil
      // V1 with a field of a later structure: -32602
      val (later, laterCalls) = send(JObject(attributes.updated("timestamp", JString("0x1"))), version = 1)
      later.error.map(_.code) shouldBe Some(-32602)
      laterCalls shouldBe Nil
      // malformed attributes on V1 are -38003 like on any version
      refused(JObject(v1.without("timestamp")), "timestamp", "V1 without timestamp", version = 1)
    }

    // B-1208. paris.md engine_forkchoiceUpdatedV1 point 2: a head that is a VALID ancestor of the canonical head may be
    // skipped, and the answer is then VALID with a null payloadId: no payload build begins, so the attributes are not
    // looked at. Point 8 allows -38003 only once the forkchoice state "has been applied successfully". go-ethereum
    // returns `valid(nil)` for such a head before it verifies the attributes.
    "not judge the attributes when the service skipped the update" taggedAs (UnitTest, ConsensusTest) in {
      val malformed = JObject(attributes.without("timestamp"))
      val notAnObject = JString("0x01")
      val wrongStructure = JObject(attributes.without("parentBeaconBlockRoot")) // -38003 on V3
      val wrongFork = JObject(attributes.updated("timestamp", JString("0x1"))) // -38005 on V3
      Seq(malformed, notAnObject, wrongStructure, wrongFork).foreach { attrs =>
        val (response, calls) = send(attrs, skipped = true)
        withClue(s"$attrs, error=${response.error}: ") {
          response.error shouldBe None
          (response.result.get \ "payloadStatus" \ "status") shouldBe JString("VALID")
          (response.result.get \ "payloadId") shouldBe JNull
          calls shouldBe List(None)
        }
        // the control: on a head the update was applied to, the same attributes are the error
        send(attrs)._1.error.map(_.code) should (be(Some(InvalidAttributes)).or(be(Some(UnsupportedFork))))
      }
    }

    "not put the skip on the wire" taggedAs (UnitTest, ConsensusTest) in {
      val (response, _) = send(JNull, skipped = true)
      response.result.get match
        case JObject(fields) => fields.map(_._1).toSet shouldBe Set("payloadStatus", "payloadId")
        case other           => fail(s"expected an object, got $other")
    }
  }
