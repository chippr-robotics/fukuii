package com.chipprbots.ethereum.jsonrpc

import org.json4s.JsonAST.*

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.jsonrpc.AdminService.AdminMaxPeersRequest
import com.chipprbots.ethereum.jsonrpc.TxPoolService.TxPoolBesuPendingTransactionsRequest
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 037 S3 (fukuii.bigint-from-untrusted): an integer parameter outside the range its method takes is refused with
  * InvalidParams, never narrowed. BigInt.toInt keeps the low 32 bits, so 2^32 + 5 used to become 5 and 2^31 a negative
  * number.
  */
class JsonIntegerRangeDecodingSpec extends AnyFlatSpec with Matchers:

  private val TwoTo32Plus5 = BigInt(2).pow(32) + 5
  private val TwoTo31 = BigInt(2).pow(31)

  private def maxPeers(n: BigInt) =
    AdminJsonMethodsImplicits.admin_maxPeers.decodeJson(Some(JArray(JInt(n) :: Nil)))

  private def pending(n: BigInt) =
    TxPoolJsonMethodsImplicits.txpool_besuPendingTransactions.decodeJson(Some(JArray(JInt(n) :: Nil)))

  private def traceFilter(fields: (String, JValue)*) =
    TraceJsonMethodsImplicits.trace_filter.decodeJson(Some(JArray(JObject(fields.toList) :: Nil)))

  "admin_maxPeers" should "decode a value in Int range" taggedAs (UnitTest, RPCTest) in {
    maxPeers(25) shouldBe Right(AdminMaxPeersRequest(25))
  }

  it should "refuse a value outside Int range instead of narrowing it" taggedAs (UnitTest, RPCTest) in {
    maxPeers(TwoTo32Plus5).isLeft shouldBe true
    maxPeers(TwoTo31).isLeft shouldBe true
  }

  "txpool_besuPendingTransactions" should "decode a limit in Int range" taggedAs (UnitTest, RPCTest) in {
    pending(3) shouldBe Right(TxPoolBesuPendingTransactionsRequest(Some(3)))
  }

  it should "refuse a limit outside Int range instead of narrowing it" taggedAs (UnitTest, RPCTest) in {
    pending(TwoTo32Plus5).isLeft shouldBe true
  }

  "trace_filter" should "decode after and count in range" taggedAs (UnitTest, RPCTest) in {
    val decoded = traceFilter("after" -> JInt(2), "count" -> JInt(10))
    decoded.map(r => (r.after, r.count)) shouldBe Right((Some(2), Some(10)))
  }

  it should "refuse an after or count outside 0..Int.MaxValue" taggedAs (UnitTest, RPCTest) in {
    traceFilter("count" -> JInt(TwoTo32Plus5)).isLeft shouldBe true
    traceFilter("after" -> JInt(TwoTo31)).isLeft shouldBe true
    traceFilter("count" -> JInt(-1)).isLeft shouldBe true
  }

  it should "leave after and count unset when absent" taggedAs (UnitTest, RPCTest) in {
    traceFilter().map(r => (r.after, r.count)) shouldBe Right((None, None))
  }
