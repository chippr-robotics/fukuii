package com.chipprbots.ethereum.stratum.protocol

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.json4s.JsonAST.*
import org.json4s.native.JsonMethods.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.domain.Address
import com.chipprbots.ethereum.stratum.protocol.EthProxyCodec.*
import com.chipprbots.ethereum.testing.Tags.*

/** Spec 031 S3 (T029): each request and response shape of `contracts/stratum.md` § EthProxy, the two login forms, and
  * the errors of malformed JSON, oversize-safe nesting and unknown methods; and R-07's first-message detection.
  */
class EthProxyCodecSpec extends AnyFlatSpec with Matchers:

  private val address = "0x00000000000000000000000000000000000c0ffe"
  private val addr = Address(address)

  private def request(line: String): StratumRequest = StratumRequest.parse(line).fold(m => fail(m.reason), identity)
  private def decoded(line: String): Either[Refused, Request] = decode(request(line))
  private def json(line: String): JValue = parse(line)

  "eth_submitLogin" should "take the bare address with the worker field, as the lab ASIC sends it" taggedAs UnitTest in {
    decoded(
      s"""{"id":1,"jsonrpc":"2.0","method":"eth_submitLogin","params":["$address","x"],"worker":"ipollo"}"""
    ) shouldBe
      Right(SubmitLogin(JInt(1), Login(addr, "ipollo")))
  }

  it should "take address.worker, and default the worker" taggedAs UnitTest in {
    decoded(s"""{"id":2,"method":"eth_submitLogin","params":["$address.rig-1_a.b"]}""") shouldBe
      Right(SubmitLogin(JInt(2), Login(addr, "rig-1_a.b")))
    decoded(s"""{"id":"a","method":"eth_submitLogin","params":["$address"]}""") shouldBe
      Right(SubmitLogin(JString("a"), Login(addr, DefaultWorker)))
    // a trailing dot names no worker
    parseLogin(s"$address.", None) shouldBe Right(Login(addr, DefaultWorker))
    parseLogin(s"$address.", Some("ipollo")) shouldBe Right(Login(addr, "ipollo"))
  }

  it should "accept a checksummed address and one without 0x" taggedAs UnitTest in {
    parseLogin("0x00000000000000000000000000000000000c0ffe", None).map(_.address) shouldBe Right(addr)
    parseLogin(address.drop(2), None).map(_.address) shouldBe Right(addr)
  }

  it should "refuse a bad address and the zero address with error 24" taggedAs UnitTest in {
    Seq(
      """["0x1234"]""",
      """["0x0000000000000000000000000000000000000000"]""",
      """["0x1234.rig"]""",
      """[]""",
      """[42]"""
    ).foreach { params =>
      withClue(params) {
        decoded(s"""{"id":3,"method":"eth_submitLogin","params":$params}""").left.map(_.error.code) shouldBe Left(24)
      }
    }
  }

  it should "keep an overlong or odd worker name as a label, never refusing the login (S5, herald)" taggedAs UnitTest in {
    parseLogin(s"$address.bad worker", None).map(_.worker) shouldBe Right("bad_worker")
    parseLogin(s"$address.${"w" * 33}", None).map(_.worker) shouldBe Right("w" * 32)
    parseLogin(s"$address.r\u00efg", None).map(_.worker) shouldBe Right("r_g")
    parseLogin(address, Some("   ")).map(_.worker) shouldBe Right(DefaultWorker)
    parseLogin(address, Some("rig\u001b[31m")).map(_.worker) shouldBe Right("rig__31m")
    workerLabel("ok.rig-1_x") shouldBe "ok.rig-1_x"
  }

  "eth_getWork and eth_submitHashrate" should "decode" taggedAs UnitTest in {
    decoded("""{"id":4,"method":"eth_getWork","params":[]}""") shouldBe Right(GetWork(JInt(4)))
    decoded("""{"id":5,"method":"eth_getWork"}""") shouldBe Right(GetWork(JInt(5)))
    decoded("""{"id":6,"method":"eth_submitHashrate","params":["0x5f5e100","0xabc"]}""") shouldBe
      Right(SubmitHashrate(JInt(6), Some(BigInt(100000000))))
    decoded("""{"id":7,"method":"eth_submitHashrate","params":["junk"]}""") shouldBe Right(
      SubmitHashrate(JInt(7), None)
    )
    // never negative, and ASCII digits only
    Seq("-0x5", "0x-5", "-5", "0x\uff11\uff12", "\u0661\u0662").foreach { rate =>
      withClue(rate) {
        decoded(s"""{"id":7,"method":"eth_submitHashrate","params":["$rate"]}""") shouldBe Right(
          SubmitHashrate(JInt(7), None)
        )
      }
    }
  }

  "eth_submitWork" should "decode 8, 32 and 32 bytes of hex, with or without 0x, in either case" taggedAs UnitTest in {
    val nonce = "0x" + "ab" * 8
    val seal = "0x" + "CD" * 32
    val mix = "ef" * 32
    decoded(s"""{"id":8,"method":"eth_submitWork","params":["$nonce","$seal","$mix"]}""") shouldBe Right(
      SubmitWork(
        JInt(8),
        ByteString(Hex.decode("ab" * 8)),
        ByteString(Hex.decode("cd" * 32)),
        ByteString(Hex.decode("ef" * 32))
      )
    )
    // a fourth param (a worker name some proxies add) is ignored
    decoded(s"""{"id":8,"method":"eth_submitWork","params":["$nonce","$seal","$mix","rig1"]}""").map(_.id) shouldBe
      Right(JInt(8))
  }

  it should "refuse Unicode digits that are not ASCII hex with error -1, and never throw (C1)" taggedAs UnitTest in {
    val ok32 = "0x" + "00" * 32
    // fullwidth (U+FF10..), Arabic-Indic (U+0660..) and Devanagari (U+0966..) digits: Character.digit takes them all
    Seq("\uff11", "\u0661", "\u0967").foreach { digit =>
      val nonce = "0x" + digit * 16
      withClue(nonce) {
        decoded(s"""{"id":9,"method":"eth_submitWork","params":["$nonce","$ok32","$ok32"]}""").left.map(
          _.error.code
        ) shouldBe Left(-1)
        decoded(s"""{"id":9,"method":"eth_submitWork","params":["0x${"ab" * 8}","0x${digit * 64}","$ok32"]}""").left
          .map(_.error.code) shouldBe Left(-1)
      }
    }
    // in a login too: 24, not an exception
    decoded(s"""{"id":3,"method":"eth_submitLogin","params":["0x${"\uff11" * 40}"]}""").left.map(
      _.error.code
    ) shouldBe Left(24)
  }

  it should "refuse wrong lengths, non-hex and a wrong count with error -1" taggedAs UnitTest in {
    val ok32 = "0x" + "00" * 32
    Seq(
      s"""["0x${"ab" * 7}","$ok32","$ok32"]""",
      s"""["0x${"ab" * 8}","0x${"00" * 31}","$ok32"]""",
      s"""["0x${"zz" * 8}","$ok32","$ok32"]""",
      s"""["0x${"ab" * 8}","$ok32"]""",
      s"""[1,2,3]"""
    ).foreach { params =>
      withClue(params) {
        decoded(s"""{"id":9,"method":"eth_submitWork","params":$params}""").left.map(_.error.code) shouldBe Left(-1)
      }
    }
  }

  "An unknown method" should "be error 20, echoing the id" taggedAs UnitTest in {
    decoded("""{"id":10,"method":"mining.extranonce.subscribe","params":[]}""") match
      case Left(Refused(id, error)) =>
        id shouldBe JInt(10)
        error.code shouldBe 20
      case other => fail(s"not refused: $other")
  }

  "A line" should "be malformed when it is not JSON, not an object, has no method, or nests too deep" taggedAs UnitTest in {
    Seq("not json", "[1,2]", """{"id":1}""", """{"id":1,"method":"eth_getWork","params":"x"}""", "[" * 20 + "]" * 20)
      .foreach(line => withClue(line)(StratumRequest.parse(line).isLeft shouldBe true))
    StratumRequest.parse("""{"id":12,"method":"x","params":{}}""").left.map(_.id) shouldBe Left(JInt(12))
    // brackets inside strings are not nesting
    StratumRequest.parse(s"""{"id":1,"method":"eth_getWork","params":["${"[" * 50}"]}""").isRight shouldBe true
  }

  "The responses" should "have the EthProxy shapes" taggedAs UnitTest in {
    json(result(JInt(1), JBool(true))) shouldBe json("""{"id":1,"jsonrpc":"2.0","result":true}""")
    result(JString("x"), JBool(true)) shouldBe """{"id":"x","jsonrpc":"2.0","result":true}"""
    error(JInt(2), StratumError.unauthorized("Unauthorized")) shouldBe
      """{"id":2,"jsonrpc":"2.0","result":null,"error":{"code":24,"message":"Unauthorized"}}"""
    val w = EthProxyWork(
      ByteString(Hex.decode("11" * 32)),
      ByteString(Hex.decode("22" * 32)),
      ByteString(Hex.decode("00000000" + "ff" * 28)),
      BigInt(17560784)
    )
    val array = s"""["0x${"11" * 32}","0x${"22" * 32}","0x00000000${"ff" * 28}","0x10bf4d0"]"""
    work(JInt(3), w) shouldBe s"""{"id":3,"jsonrpc":"2.0","result":$array}"""
    push(w) shouldBe s"""{"id":0,"jsonrpc":"2.0","result":$array}"""
  }

  "The first message" should "select the dialect (R-07)" taggedAs UnitTest in {
    import Dialect.Detection.*
    Dialect.detect(request(s"""{"id":1,"method":"eth_submitLogin","params":["$address"]}""")) shouldBe
      Selected(Dialect.EthProxy)
    Dialect.detect(request("""{"id":1,"method":"eth_getWork"}""")) shouldBe Selected(Dialect.EthProxy)
    Dialect.detect(
      request("""{"id":1,"method":"mining.subscribe","params":["m/1","EthereumStratum/1.0.0"]}""")
    ) shouldBe
      Selected(Dialect.Es1)
    Dialect.detect(request("""{"id":1,"method":"mining.subscribe","params":["cgminer/4.10"]}""")) shouldBe Unrecognised
    Dialect.detect(request("""{"id":1,"method":"eth_submitWork","params":[]}""")) shouldBe Unrecognised
  }
