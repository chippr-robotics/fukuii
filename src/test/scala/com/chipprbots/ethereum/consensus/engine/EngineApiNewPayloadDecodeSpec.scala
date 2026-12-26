package com.chipprbots.ethereum.consensus.engine

import java.util.concurrent.atomic.AtomicReference

import org.apache.pekko.util.ByteString

import cats.effect.IO
import cats.effect.unsafe.IORuntime

import org.bouncycastle.util.encoders.Hex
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

/** The execution payload object of `engine_newPayloadV1..V5`, as JSON (B-1198, B-1189).
  *
  * execution-apis (cancun.md, engine_newPayloadV3; shanghai.md for V2): the payload "MUST strictly match" its
  * structure, `-32602` otherwise. go-ethereum decodes the object before any version check (gencodec over hexutil
  * types): a missing or null required field, a hash that is not 32 bytes, an address that is not 20, DATA without `0x`
  * or with an odd digit count, a QUANTITY with leading zeros, without digits, given as a JSON number or wider than its
  * type, and an array element of the wrong type are each `-32602`, and the payload is never looked at.
  *
  * fukuii answered a decode failure INVALID, read a missing quantity as zero and a missing transaction list as empty,
  * dropped array elements of the wrong type, took a hash of any length, and let a timestamp of 2^63 or more wrap
  * negative. What stays INVALID with a null latestValidHash, decided by the service on a well-formed object: bytes that
  * are not a transaction, extraData above 32 bytes, a bloom that is not 256 bytes, an undecodable block access list.
  */
class EngineApiNewPayloadDecodeSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val Ts: Long = EngineTestChain.CancunTimestamp
  private val hash = "0x" + "11" * 32
  private val address = "0x" + "22" * 20
  private val bloom = "0x" + "00" * 256

  private val payload: List[(String, JValue)] = List(
    "parentHash" -> JString(hash),
    "feeRecipient" -> JString(address),
    "stateRoot" -> JString(hash),
    "receiptsRoot" -> JString(hash),
    "logsBloom" -> JString(bloom),
    "prevRandao" -> JString(hash),
    "blockNumber" -> JString("0x1"),
    "gasLimit" -> JString("0x1c9c380"),
    "gasUsed" -> JString("0x0"),
    "timestamp" -> JString("0x" + Ts.toHexString),
    "extraData" -> JString("0x"),
    "baseFeePerGas" -> JString("0x7"),
    "blockHash" -> JString(hash),
    "transactions" -> JArray(Nil),
    "withdrawals" -> JArray(Nil),
    "blobGasUsed" -> JString("0x0"),
    "excessBlobGas" -> JString("0x0")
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

  /** engine_newPayloadV3 with `fields` as the payload: the response and the payload the service received, if any. */
  private def send(fields: List[(String, JValue)]): (JsonRpcResponse, Option[ExecutionPayload]) =
    val received = new AtomicReference[Option[ExecutionPayload]](None)
    val service = new EngineApiService(null, null, null, null, None)(using null, null):
      override def newPayload(payload: ExecutionPayload): IO[PayloadStatusV1] =
        received.set(Some(payload))
        IO.pure(PayloadStatusV1(PayloadStatus.Syncing, latestValidHash = None, validationError = None))
    val params = List(JObject(fields), JArray(Nil), JString(hash))
    val response = new EngineApiController(service, None, EngineTestChain.config)
      .handleRequest(JsonRpcRequest("2.0", "engine_newPayloadV3", Some(JArray(params)), Some(JInt(7))))
      .unsafeRunSync()
    (response, received.get())

  /** The payload is refused with -32602, the message names `key`, the request's id is kept, the service not reached. */
  private def refused(fields: List[(String, JValue)], key: String, what: String): Unit =
    val (response, received) = send(fields)
    withClue(s"$what, error=${response.error}, result=${response.result}: ") {
      response.error.map(_.code) shouldBe Some(-32602)
      response.error.map(_.message).getOrElse("") should include(key)
      response.result shouldBe None
      response.id shouldBe JInt(7)
      received shouldBe None
    }

  private def accepted(fields: List[(String, JValue)]): ExecutionPayload =
    val (response, received) = send(fields)
    withClue(s"error=${response.error}: ")(response.error shouldBe None)
    received.getOrElse(fail("the service was not reached"))

  private def bytes(hex: String): ByteString = ByteString(Hex.decode(hex.drop(2)))

  "engine_newPayload's payload object" should {

    "reach the service with every field as sent" taggedAs (UnitTest, ConsensusTest) in {
      val p = accepted(
        payload
          .updated("transactions", JArray(List(JString("0x02c0"), JString("0XABCD"))))
          .updated("withdrawals", JArray(List(JObject(withdrawal))))
          .updated("extraData", JString("0x0102"))
          .updated("gasLimit", JString("0xffffffffffffffff"))
          .updated("baseFeePerGas", JString("0x" + "f" * 64))
          .updated("stateRoot", JString("0X" + "aB" * 32))
      )
      p.parentHash shouldBe bytes(hash)
      p.feeRecipient.bytes shouldBe bytes(address)
      p.stateRoot shouldBe bytes("0x" + "ab" * 32)
      p.logsBloom shouldBe bytes(bloom)
      p.blockNumber shouldBe BigInt(1)
      p.gasLimit shouldBe (BigInt(1) << 64) - 1
      p.gasUsed shouldBe BigInt(0)
      p.timestamp shouldBe Ts
      p.extraData shouldBe bytes("0x0102")
      p.baseFeePerGas shouldBe (BigInt(1) << 256) - 1
      p.transactions shouldBe Seq(bytes("0x02c0"), bytes("0xabcd"))
      p.withdrawals.map(_.map(w => (w.index, w.validatorIndex, w.address.bytes, w.amount))) shouldBe
        Some(Seq((BigInt(1), BigInt(2), bytes(address), BigInt(3))))
      p.blobGasUsed shouldBe Some(BigInt(0))
      p.excessBlobGas shouldBe Some(BigInt(0))
    }

    "ignore a field it does not know" taggedAs (UnitTest, ConsensusTest) in {
      accepted(payload :+ ("somethingElse" -> JString("0x1"))).blockNumber shouldBe BigInt(1)
    }

    "refuse a required field that is absent or null" taggedAs (UnitTest, ConsensusTest) in {
      Seq(
        "parentHash",
        "feeRecipient",
        "stateRoot",
        "receiptsRoot",
        "logsBloom",
        "prevRandao",
        "blockNumber",
        "gasLimit",
        "gasUsed",
        "timestamp",
        "extraData",
        "baseFeePerGas",
        "blockHash",
        "transactions"
      ).foreach { key =>
        refused(payload.without(key), key, s"$key absent")
        refused(payload.updated(key, JNull), key, s"$key null")
      }
    }

    "refuse a hash that is not 32 bytes and an address that is not 20" taggedAs (UnitTest, ConsensusTest) in {
      Seq("parentHash", "stateRoot", "receiptsRoot", "prevRandao", "blockHash").foreach { key =>
        refused(payload.updated(key, JString("0x" + "11" * 31)), key, s"$key of 31 bytes")
        refused(payload.updated(key, JString("0x" + "11" * 33)), key, s"$key of 33 bytes")
        refused(payload.updated(key, JString("0x")), key, s"$key empty")
      }
      refused(payload.updated("feeRecipient", JString("0x" + "22" * 19)), "feeRecipient", "19 bytes")
      refused(payload.updated("feeRecipient", JString("0x" + "22" * 21)), "feeRecipient", "21 bytes")
    }

    "refuse DATA without 0x, with an odd digit count, with a character that is not hex, or not a string" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      Seq[JValue](JString("11" * 32), JString("0x" + "11" * 31 + "1"), JString("0x" + "zz" * 32), JInt(1)).foreach {
        bad =>
          refused(payload.updated("parentHash", bad), "parentHash", s"parentHash $bad")
      }
      Seq[JValue](JString("0102"), JString("0x1"), JString("0xzz"), JInt(1)).foreach { bad =>
        refused(payload.updated("extraData", bad), "extraData", s"extraData $bad")
        refused(payload.updated("logsBloom", bad), "logsBloom", s"logsBloom $bad")
      }
    }

    "refuse a QUANTITY with leading zeros, without digits, without 0x, given as a number, or not hex" taggedAs (
      UnitTest,
      ConsensusTest
    ) in {
      Seq("blockNumber", "gasLimit", "gasUsed", "timestamp", "baseFeePerGas").foreach { key =>
        Seq[JValue](JString("0x01"), JString("0x00"), JString("0x"), JString("1"), JInt(1), JString("0xg")).foreach {
          bad => refused(payload.updated(key, bad), key, s"$key $bad")
        }
      }
    }

    "refuse a QUANTITY wider than its type" taggedAs (UnitTest, ConsensusTest) in {
      Seq("blockNumber", "gasLimit", "gasUsed").foreach { key =>
        refused(payload.updated(key, JString("0x1" + "0" * 16)), key, s"$key of 2^64")
      }
      refused(payload.updated("baseFeePerGas", JString("0x1" + "0" * 64)), "baseFeePerGas", "2^256")
      // go-ethereum takes a timestamp up to 2^64 - 1; here it is a signed 64-bit value, and one from 2^63 on would
      // read as negative, that is, as before every fork
      refused(payload.updated("timestamp", JString("0x8" + "0" * 15)), "timestamp", "2^63")
      refused(payload.updated("timestamp", JString("0x1" + "0" * 16)), "timestamp", "2^64")
    }

    "refuse a transaction list that is not a list of DATA" taggedAs (UnitTest, ConsensusTest) in {
      Seq[JValue](
        JArray(List(JNull)),
        JArray(List(JString("0x02c0"), JInt(1))),
        JArray(List(JString("02c0"))),
        JArray(List(JString("0x2"))),
        JString("0x")
      ).foreach(bad => refused(payload.updated("transactions", bad), "transactions", s"transactions $bad"))
    }

    "refuse withdrawals that are not a list of withdrawal objects" taggedAs (UnitTest, ConsensusTest) in {
      Seq[JValue](
        JArray(List(JNull)),
        JArray(List(JInt(1))),
        JArray(List(JObject(Nil))),
        JArray(List(JObject(withdrawal.without("amount")))),
        JArray(List(JObject(withdrawal.updated("address", JString("0x" + "22" * 19))))),
        JArray(List(JObject(withdrawal.updated("index", JString("0x01"))))),
        JArray(List(JObject(withdrawal.updated("amount", JString("0x1" + "0" * 16))))),
        JString("0x")
      ).foreach(bad => refused(payload.updated("withdrawals", bad), "withdrawals", s"withdrawals $bad"))
    }

    "refuse a blob gas field that is not a 64-bit QUANTITY" taggedAs (UnitTest, ConsensusTest) in {
      Seq("blobGasUsed", "excessBlobGas").foreach { key =>
        Seq[JValue](JInt(0), JString("0x00"), JString("0x"), JString("0x1" + "0" * 16), JArray(Nil)).foreach { bad =>
          refused(payload.updated(key, bad), key, s"$key $bad")
        }
      }
    }

    "refuse a block access list or slot number that is not well-formed" taggedAs (UnitTest, ConsensusTest) in {
      refused(payload.updated("blockAccessList", JString("0xc")), "blockAccessList", "odd digits")
      refused(payload.updated("blockAccessList", JString("c0")), "blockAccessList", "no 0x")
      refused(payload.updated("slotNumber", JString("0x1" + "0" * 16)), "slotNumber", "2^64")
      refused(payload.updated("slotNumber", JString("0x00")), "slotNumber", "leading zero")
      refused(payload.updated("slotNumber", JInt(1)), "slotNumber", "a JSON number")
      // the refusal names the field and does not repeat a value that can be megabytes
      val (response, _) = send(payload.updated("blockAccessList", JString("0x" + "c0" * 4096 + "c")))
      response.error.map(_.message.length).getOrElse(0) should be < 200
    }

    "take an explicit null for an optional field as its absence" taggedAs (UnitTest, ConsensusTest) in {
      // hive marshals `withdrawals` on every call, so engine_newPayloadV1 arrives with "withdrawals": null
      val received = new AtomicReference[Option[ExecutionPayload]](None)
      val service = new EngineApiService(null, null, null, null, None)(using null, null):
        override def newPayload(payload: ExecutionPayload): IO[PayloadStatusV1] =
          received.set(Some(payload))
          IO.pure(PayloadStatusV1(PayloadStatus.Syncing, latestValidHash = None, validationError = None))
      val paris = payload
        .without("blobGasUsed")
        .without("excessBlobGas")
        .updated("withdrawals", JNull)
        .updated("timestamp", JString("0x" + (EngineTestChain.ShanghaiTimestamp - 1).toHexString))
      val v1 = new EngineApiController(service, None, EngineTestChain.config)
        .handleRequest(JsonRpcRequest("2.0", "engine_newPayloadV1", Some(JArray(List(JObject(paris)))), Some(JInt(7))))
        .unsafeRunSync()
      withClue(s"error=${v1.error}: ")(v1.error shouldBe None)
      received.get().map(_.withdrawals) shouldBe Some(None)

      // on V3 a null blob gas field decodes, and it is the version check that refuses the call
      Seq("blobGasUsed", "excessBlobGas").foreach { key =>
        val (response, reached) = send(payload.updated(key, JNull))
        response.error.map(_.code) shouldBe Some(-32602)
        response.error.map(_.message).getOrElse("") should include("requires blobGasUsed and excessBlobGas")
        reached shouldBe None
      }
    }

    "refuse a first parameter that is not an object" taggedAs (UnitTest, ConsensusTest) in {
      val service = new EngineApiService(null, null, null, null, None)(using null, null)
      Seq[JValue](JNull, JString("0x"), JArray(Nil)).foreach { bad =>
        val response = new EngineApiController(service, None, EngineTestChain.config)
          .handleRequest(
            JsonRpcRequest(
              "2.0",
              "engine_newPayloadV3",
              Some(JArray(List(bad, JArray(Nil), JString(hash)))),
              Some(JInt(7))
            )
          )
          .unsafeRunSync()
        withClue(s"$bad: ")(response.error.map(_.code) shouldBe Some(-32602))
      }
    }
  }
