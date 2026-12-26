package com.chipprbots.ethereum.consensus.engine

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import org.json4s.JsonAST.JArray
import org.json4s.JsonAST.JInt
import org.json4s.JsonAST.JNull
import org.json4s.JsonAST.JObject
import org.json4s.JsonAST.JString
import org.json4s.JsonAST.JValue
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.testing.EngineTestChain
import com.chipprbots.ethereum.testing.Tags.*

// scalastyle:off magic.number
/** Fork-version gating for engine_newPayloadV4 — Prague/Osaka acceptance window (T10-C).
  *
  * V4 must be accepted for Prague and Osaka timestamps, and rejected (UNSUPPORTED_FORK -38005) for any pre-Prague
  * timestamp and from Amsterdam on (execution-apis amsterdam.md "Update the methods of previous forks"; V5 takes over).
  * An ExecutionPayloadV4 field (`slotNumber`, `blockAccessList`) sent to V4 is -32602 (go-ethereum NewPayloadV4; EEST
  * `bal_invalid_engine_payload_field_before_fork`, `invalid_pre_fork_block_with_slot_number`).
  *
  * Timestamps used are far-future sentinels from src/test/resources/application.conf: prague-timestamp = 9999999998
  * osaka-timestamp = 9999999999. Amsterdam is declared on a copy of that config, which the controller is given.
  */
class EngineApiNewPayloadV4Spec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val PragueTs: Long = 9999999998L
  private val PrePragueTs: Long = 9999999997L // one second before Prague
  private val AmsterdamTs: Long = 10000000003L

  private val amsterdamConfig =
    val base = EngineTestChain.config
    base.copy(forkTimestamps = base.forkTimestamps.copy(amsterdamTimestamp = Some(AmsterdamTs)))

  private val zeroHash32 = "0x" + "00" * 32
  private val zeroAddr20 = "0x" + "00" * 20
  private val zeroBloom = "0x" + "00" * 256

  /** Minimal well-formed execution payload JSON for the given timestamp. */
  private def payloadJson(timestamp: Long): JObject =
    JObject(
      "parentHash" -> JString(zeroHash32),
      "feeRecipient" -> JString(zeroAddr20),
      "stateRoot" -> JString(zeroHash32),
      "receiptsRoot" -> JString(zeroHash32),
      "logsBloom" -> JString(zeroBloom),
      "prevRandao" -> JString(zeroHash32),
      "blockNumber" -> JString("0x1"),
      "gasLimit" -> JString("0x1c9c380"),
      "gasUsed" -> JString("0x0"),
      "timestamp" -> JString("0x" + timestamp.toHexString),
      "extraData" -> JString("0x"),
      "baseFeePerGas" -> JString("0x3b9aca00"),
      "blockHash" -> JString(zeroHash32),
      "transactions" -> JArray(Nil),
      "withdrawals" -> JArray(Nil),
      "blobGasUsed" -> JString("0x0"),
      "excessBlobGas" -> JString("0x0")
    )

  private def newPayloadV4Request(timestamp: Long, extraFields: (String, JString)*): JsonRpcRequest =
    JsonRpcRequest(
      "2.0",
      "engine_newPayloadV4",
      Some(
        JArray(
          List(
            JObject(payloadJson(timestamp).obj ++ extraFields), // params[0]: execution payload
            JArray(Nil), // params[1]: expectedBlobVersionedHashes
            JString(zeroHash32), // params[2]: parentBeaconBlockRoot
            JArray(Nil) // params[3]: executionRequests
          )
        )
      ),
      Some(JInt(1))
    )

  /** A service that records the payload newPayload was reached with: a params error must be answered without it. */
  final private class Recording:
    val received = new java.util.concurrent.atomic.AtomicReference[Option[ExecutionPayload]](None)
    def reached: Boolean = received.get().isDefined
    val service: EngineApiService =
      new EngineApiService(null, null, null, null, None)(using null, null):
        override def newPayload(payload: ExecutionPayload): IO[PayloadStatusV1] =
          received.set(Some(payload))
          IO.pure(PayloadStatusV1(PayloadStatus.Syncing, latestValidHash = None, validationError = None))

  private val hash32 = JString("0x01" + "00" * 31)
  private val SlotAndBal: List[(String, JValue)] =
    List("slotNumber" -> JString("0x1"), "blockAccessList" -> JString("0xc0"))

  /** A call of `method` at `timestamp`: the payload (less `drop`, plus `extra`), then the three parameters. A parameter
    * given as None is left out, with everything after it.
    */
  private def call(
      method: String,
      timestamp: Long,
      config: com.chipprbots.ethereum.utils.BlockchainConfig = EngineTestChain.config,
      drop: Set[String] = Set.empty,
      extra: List[(String, JValue)] = Nil,
      hashes: Option[JValue] = Some(JArray(Nil)),
      root: Option[JValue] = Some(JString(zeroHash32)),
      requests: Option[JValue] = Some(JArray(Nil))
  ): (JsonRpcResponse, Boolean) =
    val (response, received) = callReceiving(method, timestamp, config, drop, extra, hashes, root, requests)
    (response, received.isDefined)

  /** As [[call]], with the payload the service received, if it was reached. */
  private def callReceiving(
      method: String,
      timestamp: Long,
      config: com.chipprbots.ethereum.utils.BlockchainConfig = EngineTestChain.config,
      drop: Set[String] = Set.empty,
      extra: List[(String, JValue)] = Nil,
      hashes: Option[JValue],
      root: Option[JValue],
      requests: Option[JValue]
  ): (JsonRpcResponse, Option[ExecutionPayload]) =
    val payload = JObject(payloadJson(timestamp).obj.filterNot(f => drop(f._1)) ++ extra)
    val tail = List(hashes, root, requests).takeWhile(_.isDefined).flatten
    val recording = new Recording
    val response = new EngineApiController(recording.service, None, config)
      .handleRequest(JsonRpcRequest("2.0", method, Some(JArray(payload :: tail)), Some(JInt(1))))
      .unsafeRunSync()
    (response, recording.received.get())

  /** The call is answered -32602 with a message naming `names`, and the service is not reached. */
  private def refused(answer: (JsonRpcResponse, Boolean), names: String): Unit =
    val (response, reached) = answer
    withClue(s"$names, error=${response.error}, result=${response.result}: ") {
      response.error.map(_.code) shouldBe Some(-32602)
      response.error.map(_.message).getOrElse("") should include(names)
      response.result shouldBe None
      reached shouldBe false
    }

  private def stubService: EngineApiService =
    new EngineApiService(null, null, null, null, None)(using null, null):
      override def newPayload(payload: ExecutionPayload): IO[PayloadStatusV1] =
        IO.pure(PayloadStatusV1(PayloadStatus.Syncing, latestValidHash = None, validationError = None))

  "engine_newPayloadV4" should {

    "pass the Prague fork gate and reach the service for a Prague-era payload" taggedAs UnitTest in {
      val controller = new EngineApiController(stubService, None, EngineTestChain.config)
      val response = controller.handleRequest(newPayloadV4Request(PragueTs)).unsafeRunSync()

      // Fork gate must not fire — error code -38005 must not be present.
      response.error.map(_.code) should not be Some(-38005)
      response.result.isDefined shouldBe true
    }

    "reject a pre-Prague payload with -38005 UNSUPPORTED_FORK" taggedAs UnitTest in {
      val controller = new EngineApiController(stubService, None, EngineTestChain.config)
      val response = controller.handleRequest(newPayloadV4Request(PrePragueTs)).unsafeRunSync()

      response.error.map(_.code) shouldBe Some(-38005)
      response.result shouldBe None
    }

    "reject a payload at an Amsterdam timestamp with -38005 UNSUPPORTED_FORK (V5 serves Amsterdam)" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val controller = new EngineApiController(stubService, None, amsterdamConfig)
      val response = controller.handleRequest(newPayloadV4Request(AmsterdamTs)).unsafeRunSync()

      response.error.map(_.code) shouldBe Some(-38005)
      response.error.map(_.message).getOrElse("") should include("V5")
      response.result shouldBe None
    }

    // B-1175: the length of extraData is the service's to judge, after the fork gate, as in go-ethereum (the version
    // checks of eth/catalyst precede ExecutableDataToBlock). A bound in the JSON decoder would answer first.
    "answer -38005, not a decoding error, for 33 bytes of extraData at an Amsterdam timestamp" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val controller = new EngineApiController(stubService, None, amsterdamConfig)
      val request = newPayloadV4Request(AmsterdamTs, "extraData" -> JString("0x" + "5a" * 33))
      val response = controller.handleRequest(request).unsafeRunSync()

      response.error.map(_.code) shouldBe Some(-38005)
      response.result shouldBe None
    }

    "still serve Prague once Amsterdam is scheduled" taggedAs (UnitTest, ConsensusTest) in {
      val controller = new EngineApiController(stubService, None, amsterdamConfig)
      val response = controller.handleRequest(newPayloadV4Request(PragueTs)).unsafeRunSync()

      response.error shouldBe None
      response.result.isDefined shouldBe true
    }

    "reject either ExecutionPayloadV4 field with -32602, before the fork window" taggedAs (UnitTest, ConsensusTest) in {
      val controller = new EngineApiController(stubService, None, amsterdamConfig)
      Seq("slotNumber" -> JString("0x1"), "blockAccessList" -> JString("0xc0")).foreach { field =>
        Seq(PragueTs, AmsterdamTs).foreach { ts =>
          val response = controller.handleRequest(newPayloadV4Request(ts, field)).unsafeRunSync()
          withClue(s"${field._1} at $ts: ") {
            response.error.map(_.code) shouldBe Some(-32602)
            response.error.map(_.message).getOrElse("") should include(field._1)
          }
        }
      }
    }
  }

  // B-1188. go-ethereum's NewPayloadV4 (eth/catalyst/api.go, 7d452b5f) refuses, in this order and each with -32602:
  // nil withdrawals, nil excessBlobGas, nil blobGasUsed, nil versioned hashes, nil beacon root, nil execution requests,
  // then slotNumber and blockAccessList present; only then the fork window (-38005). execution-apis cancun.md
  // (engine_newPayloadV3, which V4 and V5 inherit): parameters and fields "MUST strictly match" the structures, -32602
  // otherwise, and null counts as absent. fukuii checked only slotNumber, blockAccessList and the window.
  "engine_newPayloadV4's required fields and parameters" should {

    "refuse each of the three payload fields when it is absent or null" taggedAs (UnitTest, ConsensusTest) in {
      Seq("withdrawals", "excessBlobGas", "blobGasUsed").foreach { field =>
        refused(call("engine_newPayloadV4", PragueTs, drop = Set(field)), field)
        refused(call("engine_newPayloadV4", PragueTs, drop = Set(field), extra = List(field -> JNull)), field)
      }
    }

    "refuse each of the three parameters when it is absent or null" taggedAs (UnitTest, ConsensusTest) in {
      refused(call("engine_newPayloadV4", PragueTs, hashes = None), "expectedBlobVersionedHashes")
      refused(call("engine_newPayloadV4", PragueTs, hashes = Some(JNull)), "expectedBlobVersionedHashes")
      refused(call("engine_newPayloadV4", PragueTs, root = None), "parentBeaconBlockRoot")
      refused(call("engine_newPayloadV4", PragueTs, root = Some(JNull)), "parentBeaconBlockRoot")
      refused(call("engine_newPayloadV4", PragueTs, requests = None), "executionRequests")
      refused(call("engine_newPayloadV4", PragueTs, requests = Some(JNull)), "executionRequests")
    }

    "refuse versioned hashes that are not a list of 32-byte values" taggedAs (UnitTest, ConsensusTest) in {
      Seq[JValue](
        JArray(List(JNull)),
        JArray(List(JInt(1))),
        JArray(List(JString("0x01" + "00" * 30))),
        JArray(List(hash32, JNull)),
        JString("0x")
      ).foreach(bad =>
        refused(call("engine_newPayloadV4", PragueTs, hashes = Some(bad)), "expectedBlobVersionedHashes")
      )
    }

    "refuse a beacon root that is not 32 bytes of DATA" taggedAs (UnitTest, ConsensusTest) in {
      Seq[JValue](JString("0x" + "00" * 31), JString("0x" + "00" * 33), JInt(0), JString("00" * 32)).foreach { bad =>
        refused(call("engine_newPayloadV4", PragueTs, root = Some(bad)), "parentBeaconBlockRoot")
      }
    }

    "refuse execution requests that are not a list of DATA" taggedAs (UnitTest, ConsensusTest) in {
      Seq[JValue](
        JArray(List(JNull)),
        JArray(List(JString("0x0"))),
        JArray(List(JString("zz"))),
        JArray(List(JString("0x0001"), JInt(2))),
        JString("0x")
      ).foreach(bad => refused(call("engine_newPayloadV4", PragueTs, requests = Some(bad)), "executionRequests"))
    }

    "answer a missing parameter before the fork window" taggedAs (UnitTest, ConsensusTest) in {
      // -32602, not -38005: before Prague, and from Amsterdam on
      refused(call("engine_newPayloadV4", PrePragueTs, root = Some(JNull)), "parentBeaconBlockRoot")
      refused(call("engine_newPayloadV4", AmsterdamTs, amsterdamConfig, root = Some(JNull)), "parentBeaconBlockRoot")
    }

    "name the first missing field in go-ethereum's order" taggedAs (UnitTest, ConsensusTest) in {
      refused(
        call("engine_newPayloadV4", PragueTs, drop = Set("withdrawals"), extra = List(SlotAndBal.head)),
        "withdrawals"
      )
      refused(call("engine_newPayloadV4", PragueTs, drop = Set("blobGasUsed"), hashes = Some(JNull)), "blobGasUsed")
      refused(
        call("engine_newPayloadV4", PragueTs, hashes = Some(JNull), root = Some(JNull)),
        "expectedBlobVersionedHashes"
      )
      refused(
        call("engine_newPayloadV4", PragueTs, requests = Some(JNull), extra = List(SlotAndBal.head)),
        "executionRequests"
      )
    }

    "name excessBlobGas before blobGasUsed, and slotNumber before blockAccessList" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      refused(call("engine_newPayloadV4", PragueTs, drop = Set("excessBlobGas", "blobGasUsed")), "excessBlobGas")
      refused(call("engine_newPayloadV4", PragueTs, extra = SlotAndBal), "slotNumber")
    }

    "refuse slotNumber at an Amsterdam timestamp with -32602, not -38005" taggedAs (UnitTest, ConsensusTest) in {
      refused(call("engine_newPayloadV4", AmsterdamTs, amsterdamConfig, extra = List(SlotAndBal.head)), "slotNumber")
    }

    "hand the service the versioned hashes, the beacon root and the requests it was sent, a 0X prefix included" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val h1 = "01" + "ab" * 31
      val h2 = "01" + "CD" * 31
      val rootHex = "11" * 32
      def bytes(hex: String) = org.apache.pekko.util.ByteString(org.bouncycastle.util.encoders.Hex.decode(hex))
      Seq("engine_newPayloadV3" -> EngineTestChain.CancunTimestamp, "engine_newPayloadV4" -> PragueTs).foreach {
        case (method, ts) =>
          val v4 = method.endsWith("V4")
          val (response, received) = callReceiving(
            method,
            ts,
            hashes = Some(JArray(List(JString("0x" + h1), JString("0X" + h2)))),
            root = Some(JString("0X" + rootHex)),
            requests = Option.when(v4)(JArray(List(JString("0X0001"), JString("0x0102"))))
          )
          withClue(s"$method, error=${response.error}: ") {
            response.error shouldBe None
            val payload = received.getOrElse(fail("the service was not reached"))
            payload.expectedBlobVersionedHashes shouldBe Some(Seq(bytes(h1), bytes(h2)))
            payload.parentBeaconBlockRoot shouldBe Some(bytes(rootHex))
            if v4 then payload.executionRequests shouldBe Some(Seq(bytes("0001"), bytes("0102")))
          }
      }
    }

    "reach the service with a complete call, one carrying versioned hashes and requests included" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      val (plain, reachedPlain) = call("engine_newPayloadV4", PragueTs)
      plain.error shouldBe None
      reachedPlain shouldBe true
      val (full, reachedFull) = call(
        "engine_newPayloadV4",
        PragueTs,
        hashes = Some(JArray(List(hash32))),
        requests = Some(JArray(List(JString("0x0001"), JString("0x0102"))))
      )
      full.error shouldBe None
      reachedFull shouldBe true
    }

    "still refuse an empty request by the request-list rule" taggedAs (UnitTest, ConsensusTest) in {
      // "0x" is well-formed DATA: it is the list rule (an entry needs its type byte) that refuses it
      val (response, reached) = call("engine_newPayloadV4", PragueTs, requests = Some(JArray(List(JString("0x")))))
      response.error.map(_.code) shouldBe Some(-32602)
      response.error.map(_.message).getOrElse("") should include("empty request")
      reached shouldBe false
    }
  }

  "engine_newPayloadV3 and V5" should {

    "refuse versioned hashes that are not a list of 32-byte values" taggedAs (UnitTest, ConsensusTest) in {
      Seq[JValue](JArray(List(JNull)), JArray(List(JString("0x01" + "00" * 30))), JString("0x")).foreach { bad =>
        refused(
          call("engine_newPayloadV3", EngineTestChain.CancunTimestamp, hashes = Some(bad), requests = None),
          "expectedBlobVersionedHashes"
        )
        refused(
          call("engine_newPayloadV5", AmsterdamTs, amsterdamConfig, extra = SlotAndBal, hashes = Some(bad)),
          "expectedBlobVersionedHashes"
        )
      }
    }

    "refuse a V3 beacon root that is not 32 bytes of DATA" taggedAs (UnitTest, ConsensusTest) in {
      Seq[JValue](JString("0x" + "00" * 31), JInt(0)).foreach { bad =>
        refused(
          call("engine_newPayloadV3", EngineTestChain.CancunTimestamp, root = Some(bad), requests = None),
          "parentBeaconBlockRoot"
        )
      }
    }

    "refuse V5 execution requests that are not a list of DATA" taggedAs (UnitTest, ConsensusTest) in {
      Seq[JValue](JArray(List(JNull)), JArray(List(JString("0x0")))).foreach { bad =>
        refused(
          call("engine_newPayloadV5", AmsterdamTs, amsterdamConfig, extra = SlotAndBal, requests = Some(bad)),
          "executionRequests"
        )
      }
    }

    // B-1203. go-ethereum's NewPayloadV3: the fields and parameters first (-32602), then
    // `checkFork(timestamp, forks.Cancun)` (-38005), which is false from Prague on. prague.md, "Update the methods of
    // previous forks": engine_newPayloadV3 answers -38005 for a payload at or after Prague's timestamp.
    "refuse V3 at a Prague or later timestamp with -38005" taggedAs (UnitTest, ConsensusTest) in {
      Seq(PragueTs -> EngineTestChain.config, AmsterdamTs -> amsterdamConfig).foreach { case (timestamp, config) =>
        val (response, reached) = call("engine_newPayloadV3", timestamp, config, requests = None)
        withClue(s"timestamp $timestamp, error=${response.error}: ") {
          response.error.map(_.code) shouldBe Some(-38005)
          reached shouldBe false
        }
      }
      // the control: one second before Prague is still Cancun
      val (response, reached) = call("engine_newPayloadV3", PrePragueTs, requests = None)
      response.error shouldBe None
      reached shouldBe true
    }

    "refuse V3 before Cancun with -38005 when the call is complete" taggedAs (UnitTest, ConsensusTest) in {
      val (response, reached) = call("engine_newPayloadV3", EngineTestChain.CancunTimestamp - 1, requests = None)
      response.error.map(_.code) shouldBe Some(-38005)
      reached shouldBe false
    }

    "answer a V3 call that lacks a field or parameter -32602 whatever its timestamp" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      Seq(EngineTestChain.CancunTimestamp - 1, EngineTestChain.CancunTimestamp, PragueTs).foreach { timestamp =>
        refused(call("engine_newPayloadV3", timestamp, drop = Set("withdrawals"), requests = None), "withdrawals")
        refused(call("engine_newPayloadV3", timestamp, drop = Set("excessBlobGas"), requests = None), "excessBlobGas")
        refused(call("engine_newPayloadV3", timestamp, drop = Set("blobGasUsed"), requests = None), "blobGasUsed")
        refused(
          call("engine_newPayloadV3", timestamp, hashes = Some(JNull), requests = None),
          "expectedBlobVersionedHashes"
        )
        refused(call("engine_newPayloadV3", timestamp, root = Some(JNull), requests = None), "parentBeaconBlockRoot")
        refused(call("engine_newPayloadV3", timestamp, root = None, requests = None), "parentBeaconBlockRoot")
      }
    }

    "name the first thing a V3 call lacks in go-ethereum's order" taggedAs (UnitTest, ConsensusTest) in {
      val ts = EngineTestChain.CancunTimestamp
      refused(
        call(
          "engine_newPayloadV3",
          ts,
          drop = Set("withdrawals", "excessBlobGas", "blobGasUsed"),
          hashes = Some(JNull),
          root = Some(JNull),
          requests = None
        ),
        "nil withdrawals post-shanghai"
      )
      refused(
        call("engine_newPayloadV3", ts, drop = Set("excessBlobGas", "blobGasUsed"), requests = None),
        "nil excessBlobGas post-cancun"
      )
      refused(
        call("engine_newPayloadV3", ts, drop = Set("blobGasUsed"), requests = None),
        "nil blobGasUsed post-cancun"
      )
      // the versioned hashes are the second parameter and are named before the beacon root
      refused(
        call("engine_newPayloadV3", ts, hashes = Some(JNull), root = Some(JNull), requests = None),
        "expectedBlobVersionedHashes"
      )
    }

    // A field of a later payload structure than the method's. It was dropped: the header was built without it, so a
    // payload go-ethereum answers INVALID (its header carries the field, which the fork's header rules refuse) could
    // be answered VALID.
    "refuse either ExecutionPayloadV4 field on V1, V2 and V3" taggedAs (UnitTest, ConsensusTest) in {
      val preShanghai = EngineTestChain.ShanghaiTimestamp - 1
      val v1 = Set("withdrawals", "blobGasUsed", "excessBlobGas")
      val v2 = Set("blobGasUsed", "excessBlobGas")
      SlotAndBal.foreach { case field @ (name, _) =>
        refused(call("engine_newPayloadV1", preShanghai, drop = v1, extra = List(field), hashes = None), name)
        refused(
          call("engine_newPayloadV2", EngineTestChain.ShanghaiTimestamp, drop = v2, extra = List(field), hashes = None),
          name
        )
        refused(
          call("engine_newPayloadV3", EngineTestChain.CancunTimestamp, extra = List(field), requests = None),
          name
        )
      }
    }

    // The fork windows of V1 and V2, which moved with the rest of their rules into the companion. V2 at Cancun is
    // -38005 before anything else (cancun.md), so also for a payload carrying blob gas fields.
    "refuse V1 from Shanghai on and V2 from Cancun on with -38005" taggedAs (UnitTest, ConsensusTest) in {
      val v1Fields = Set("withdrawals", "blobGasUsed", "excessBlobGas")
      val cases = Seq(
        call("engine_newPayloadV1", EngineTestChain.ShanghaiTimestamp, drop = v1Fields, hashes = None),
        call(
          "engine_newPayloadV2",
          EngineTestChain.CancunTimestamp,
          drop = Set("blobGasUsed", "excessBlobGas"),
          hashes = None
        ),
        call("engine_newPayloadV2", EngineTestChain.CancunTimestamp, hashes = None),
        call("engine_newPayloadV2", PragueTs, hashes = None)
      )
      cases.zipWithIndex.foreach { case ((response, reached), i) =>
        withClue(s"case $i, error=${response.error}: ") {
          response.error.map(_.code) shouldBe Some(-38005)
          reached shouldBe false
        }
      }
      // the controls: V2 serves Shanghai, with withdrawals and without blob gas fields
      val (response, reached) = call(
        "engine_newPayloadV2",
        EngineTestChain.ShanghaiTimestamp,
        drop = Set("blobGasUsed", "excessBlobGas"),
        hashes = None
      )
      response.error shouldBe None
      reached shouldBe true
    }

    "refuse an ExecutionPayloadV4 field on V3 at a Prague timestamp with -32602, not -38005" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      SlotAndBal.foreach { case field @ (name, _) =>
        refused(call("engine_newPayloadV3", PragueTs, extra = List(field), requests = None), name)
      }
    }

    // B-1192. go-ethereum's NewPayloadV2 answers -32602 for either blob gas field before Cancun; V1 had no such rule
    // here, and with one of the two fields present the field was dropped and the payload judged without it.
    "refuse either blob gas field on V1" taggedAs (UnitTest, ConsensusTest) in {
      val preShanghai = EngineTestChain.ShanghaiTimestamp - 1
      refused(
        call("engine_newPayloadV1", preShanghai, drop = Set("withdrawals", "blobGasUsed"), hashes = None),
        "excessBlobGas"
      )
      refused(
        call("engine_newPayloadV1", preShanghai, drop = Set("withdrawals", "excessBlobGas"), hashes = None),
        "blobGasUsed"
      )
      refused(call("engine_newPayloadV1", preShanghai, drop = Set("withdrawals"), hashes = None), "excessBlobGas")
      // the control: an ExecutionPayloadV1 reaches the service
      val (response, reached) = call(
        "engine_newPayloadV1",
        preShanghai,
        drop = Set("withdrawals", "blobGasUsed", "excessBlobGas"),
        hashes = None
      )
      response.error shouldBe None
      reached shouldBe true
    }

    "reach the service with complete V3 and V5 calls" taggedAs (UnitTest, ConsensusTest) in {
      val (v3, reachedV3) =
        call(
          "engine_newPayloadV3",
          EngineTestChain.CancunTimestamp,
          hashes = Some(JArray(List(hash32))),
          requests = None
        )
      v3.error shouldBe None
      reachedV3 shouldBe true
      val (v5, reachedV5) = call("engine_newPayloadV5", AmsterdamTs, amsterdamConfig, extra = SlotAndBal)
      v5.error shouldBe None
      reachedV5 shouldBe true
    }
  }
