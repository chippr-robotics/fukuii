package com.chipprbots.ethereum.jsonrpc.server

import java.util.concurrent.atomic.AtomicInteger

import cats.effect.Deferred
import cats.effect.IO
import cats.effect.unsafe.implicits.global

import org.json4s.*
import org.json4s.native.JsonMethods.*
import org.json4s.native.Serialization
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.jsonrpc.serialization.JsonSerializers
import com.chipprbots.ethereum.testing.Tags.*

/** B-1002: a batch under go-ethereum's limits (rpc/handler.go `handleBatch`). */
class JsonRpcBatchSpec extends AnyFlatSpec with Matchers:

  private given Formats = DefaultFormats + JsonSerializers.RpcErrorJsonSerializer

  private def items(json: String): List[JValue] = parse(json).asInstanceOf[JArray].arr

  private def call(id: Int, method: String = "a"): String = s"""{"jsonrpc":"2.0","method":"$method","id":$id}"""

  /** Runs `batch`; each call answers its method's name. What was answered, as (id, error code or 0), and how many ran.
    */
  private def run(
      batch: String,
      limits: JsonRpcBatch.Limits,
      deadline: IO[Unit] = IO.never,
      before: JsonRpcRequest => IO[Unit] = _ => IO.unit,
      cancelInFlight: Boolean = true
  ): (Seq[(JValue, Int)], Int) =
    val ran = new AtomicInteger
    val answers = JsonRpcBatch
      .answers(items(batch), limits, deadline, Serialization.write(_), cancelInFlight) { item =>
        JsonRpcRequest.fromJson(item) match
          case Left(refusal) => IO.pure(refusal)
          case Right(r) =>
            IO(ran.incrementAndGet()) *> before(r).as(
              Option.unless(r.isNotification)(
                JsonRpcResponse("2.0", Some(JString(r.method)), None, r.id.getOrElse(JNull))
              )
            )
      }
      .unsafeRunSync()
    val json = parse(JsonRpcBatch.entity(answers).data.utf8String).asInstanceOf[JArray].arr
    (json.map(a => (a \ "id", (a \ "error" \ "code").extractOpt[Int].getOrElse(0))), ran.get)

  private val NoLimits = JsonRpcBatch.Limits(0, 0L)

  "A batch" should "have go-ethereum's limits" taggedAs (UnitTest, RPCTest) in {
    JsonRpcBatch.Limits.Public shouldBe JsonRpcBatch.Limits(1000, 25000000L)
    JsonRpcBatch.Limits.Engine shouldBe JsonRpcBatch.Limits(2000, 250000000L)
  }

  it should "run nothing over the request limit, and answer once with the first call's id" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val limits = JsonRpcBatch.Limits(3, 0L)
    val notification = """{"jsonrpc":"2.0","method":"a"}"""
    run(s"[7,$notification,${call(5)},${call(6)}]", limits) shouldBe ((Seq((JInt(5), -32600)), 0))
    // no call to name: the id is null
    run(s"[$notification,$notification,$notification,$notification]", limits) shouldBe ((Seq((JNull, -32600)), 0))
    run(s"[${call(1)},${call(2)},${call(3)}]", limits)._2 shouldBe 3
  }

  it should "stop once its answers pass the size limit, keeping the one that passed it" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val one = Serialization.write(JsonRpcResponse("2.0", Some(JString("a")), None, JInt(1))).length
    val batch = s"""[${call(1)},${call(2)},${call(3)},{"jsonrpc":"2.0","method":"a"},7,${call(4)}]"""
    // two answers fill the limit exactly, the third passes it
    run(batch, JsonRpcBatch.Limits(0, 2L * one)) shouldBe
      ((Seq((JInt(1), 0), (JInt(2), 0), (JInt(3), 0), (JNull, -32600), (JInt(4), -32003)), 3))
    run(batch, NoLimits) shouldBe
      ((Seq((JInt(1), 0), (JInt(2), 0), (JInt(3), 0), (JNull, -32600), (JInt(4), 0)), 5))
  }

  it should "run its calls one at a time, in order" taggedAs (UnitTest, RPCTest) in {
    val running = new AtomicInteger
    val most = new AtomicInteger
    val (answers, _) = run(
      (1 to 50).map(call(_)).mkString("[", ",", "]"),
      NoLimits,
      before = _ =>
        IO(most.accumulateAndGet(running.incrementAndGet(), math.max(_, _))) *> IO.cede *>
          IO(running.decrementAndGet()).void
    )
    answers.map(_._1) shouldBe (1 to 50).map(JInt(_))
    most.get shouldBe 1
  }

  it should "answer at the deadline while a call that is not to be cancelled runs on, and run no more" taggedAs (
    UnitTest,
    RPCTest
  ) in {
    val passed = Deferred.unsafe[IO, Unit]
    val release = Deferred.unsafe[IO, Unit]
    val ended = Deferred.unsafe[IO, Unit]
    val batch = s"[${call(1)},${call(2)},${call(3)}]"
    // the deadline passes while the second call runs, and that call ends only once the batch has been answered
    val outlives = (r: JsonRpcRequest) =>
      IO.whenA(r.id.contains(JInt(2)))(passed.complete(()) *> release.get *> ended.complete(()).void)
    run(batch, NoLimits, passed.get, outlives, cancelInFlight = false) shouldBe
      ((Seq((JInt(1), 0), (JInt(2), -32002), (JInt(3), -32002)), 2))
    (release.complete(()) *> ended.get).unsafeRunSync() shouldBe (())
  }
