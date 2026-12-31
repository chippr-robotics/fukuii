package com.chipprbots.ethereum.consensus.engine

import org.apache.pekko.util.ByteString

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

import com.chipprbots.ethereum.crypto.KzgCellProofs
import com.chipprbots.ethereum.jsonrpc.JsonRpcRequest
import com.chipprbots.ethereum.jsonrpc.JsonRpcResponse
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.BlobIndex
import com.chipprbots.ethereum.transactions.BlobIndexFixtures.*
import com.chipprbots.ethereum.transactions.TxGossipGate
import com.chipprbots.ethereum.utils.ByteUtils

// scalastyle:off magic.number
/** engine_getBlobsV1, V2 and V3: the pool's blobs by versioned hash (T10-B, B-1281).
  *
  * V2 is all or nothing (execution-apis osaka.md): one missing blob makes the whole result null, never a null element
  * (B-198: Lighthouse rejects a null inside the array). V1 and V3 answer null in the place of a missing blob.
  */
class EngineApiGetBlobsSpec extends AnyWordSpec with Matchers:

  implicit val ioRuntime: IORuntime = IORuntime.global

  private val stubService: EngineApiService =
    new EngineApiService(null, null, null, null, None)(using null, null):
      override def getPayload(payloadId: ByteString): IO[Either[String, com.chipprbots.ethereum.domain.Block]] =
        IO.pure(Left("stub"))
      override def getPayloadReceipts(payloadId: ByteString) = Nil
      override def getPayloadBlobsBundle(payloadId: ByteString): BlobsBundleData = BlobsBundleData(Nil, Nil, Nil, Nil)
      override def getPayloadExecutionRequests(payloadId: ByteString) = Nil

  private def controller: EngineApiController = new EngineApiController(stubService)

  private val NoCells = "0x" + "00" * 16

  private def blobsRequest(method: String, hashes: List[String]): JsonRpcRequest =
    JsonRpcRequest(
      "2.0",
      method,
      Some(JArray(JArray(hashes.map(JString(_))) :: (if method.endsWith("V4") then List(JString(NoCells)) else Nil))),
      Some(JInt(1))
    )

  private val versions = (1 to 4).map(v => s"engine_getBlobsV$v")

  private def capabilitiesRequest: JsonRpcRequest =
    JsonRpcRequest("2.0", "engine_exchangeCapabilities", Some(JArray(List(JArray(Nil)))), Some(JInt(1)))

  /** A node whose pool holds blobs 1 and 2 with cell proofs and blob 3 with a blob proof. */
  private class Holding(osaka: Boolean = true, synced: Boolean = true):
    val index = new BlobIndex
    index.put(ByteString("a"), Seq(hash(1), hash(2)), networkForm(Seq(1, 2), version = 1))
    index.put(ByteString("b"), Seq(hash(3)), networkForm(Seq(3), version = 0))
    val service: EngineApiService =
      new EngineApiService(
        null,
        null,
        null,
        null,
        None,
        txGossipGate = Some(new TxGossipGate(initiallySynced = synced)),
        blobIndex = index
      )(using null, null):
        override def osakaAtHead: Boolean = osaka
    val controller = new EngineApiController(service)
    def ask(version: Int, blobs: Int*): JsonRpcResponse =
      controller
        .handleRequest(blobsRequest(s"engine_getBlobsV$version", blobs.map(i => hex(hash(i))).toList))
        .unsafeRunSync()

  private def hex(bytes: ByteString): String = "0x" + bytes.map("%02x".format(_)).mkString
  private def v1(i: Int): JValue =
    JObject("blob" -> JString(hex(blob(i))), "proof" -> JString(hex(proofs(i, 0).head)))
  private def v2(i: Int): JValue =
    JObject("blob" -> JString(hex(blob(i))), "proofs" -> JArray(proofs(i, 1).map(p => JString(hex(p))).toList))

  "engine_getBlobs with blobs in the pool" should {

    "answer V2 and V3 with each blob and its 128 cell proofs, in request order, repeats included" taggedAs UnitTest in {
      val node = new Holding
      for version <- Seq(2, 3) do node.ask(version, 2, 1, 2).result shouldBe Some(JArray(List(v2(2), v2(1), v2(2))))
    }

    "answer V2 with null, and V3 with null in its place, when one blob is missing" taggedAs UnitTest in {
      val node = new Holding
      node.ask(2, 1, 9).result shouldBe Some(JNull)
      node.ask(3, 1, 9, 2).result shouldBe Some(JArray(List(v2(1), JNull, v2(2))))
      node.ask(3, 9).result shouldBe Some(JArray(List(JNull)))
    }

    "count a sidecar without cell proofs as missing for V2 and V3" taggedAs UnitTest in {
      val node = new Holding
      node.ask(2, 3).result shouldBe Some(JNull)
      node.ask(3, 3, 1).result shouldBe Some(JArray(List(JNull, v2(1))))
    }

    "answer V1 with a blob and its one proof before Osaka, and -38005 from Osaka" taggedAs UnitTest in {
      new Holding(osaka = false).ask(1, 3, 1, 9).result shouldBe Some(JArray(List(v1(3), JNull, JNull)))
      val refused = new Holding().ask(1, 3)
      refused.result shouldBe None
      refused.error.map(_.code) shouldBe Some(-38005)
    }

    "answer V2 and V3 with null before Osaka" taggedAs UnitTest in {
      val node = new Holding(osaka = false)
      for version <- Seq(2, 3) do node.ask(version, 1).result shouldBe Some(JNull)
    }

    "answer V2 and V3 with null while the node is syncing" taggedAs UnitTest in {
      val node = new Holding(synced = false)
      for version <- Seq(2, 3); blobs <- Seq(Seq(1), Nil) do node.ask(version, blobs*).result shouldBe Some(JNull)
    }
  }

  // The second blob of the execution-apis' example of this method: the field elements 1 to 4096.
  private object Counting:
    com.chipprbots.ethereum.crypto.KzgTestSetup.ensureLoaded()
    val blob: Array[Byte] = Array.tabulate(4096)(i => BigInt(i + 1)).flatMap(ByteUtils.bigIntToBytes(_, 32))
    private val (allCells, allProofs) = KzgCellProofs.computeCellsAndKzgProofs(blob)
    val cells: Seq[String] = allCells.toSeq.map(c => hex(ByteString(c)))
    val proofs: Seq[String] = allProofs.toSeq.map(p => hex(ByteString(p)))
    val commitment: ByteString = ByteString(ethereum.ckzg4844.CKZG4844JNI.blobToKzgCommitment(blob))
    val versionedHash: ByteString =
      ByteString(1.toByte) ++ ByteString(com.chipprbots.ethereum.crypto.sha256(commitment.toArray[Byte]).drop(1))

  "engine_getBlobsV4" should {

    def node(osaka: Boolean = true, synced: Boolean = true): Holding =
      val holding = new Holding(osaka, synced)
      holding.index.put(
        ByteString("c"),
        Seq(Counting.versionedHash),
        networkForm(
          Seq(ByteString(Counting.blob)),
          Seq(Counting.commitment),
          Counting.proofs.map(p => ByteString(org.bouncycastle.util.encoders.Hex.decode(p.drop(2)))),
          version = 1
        )
      )
      holding
    def ask(holding: Holding, mask: JValue, hashes: ByteString*): JsonRpcResponse =
      val params = JArray(List(JArray(hashes.map(h => JString(hex(h))).toList), mask))
      holding.controller
        .handleRequest(JsonRpcRequest("2.0", "engine_getBlobsV4", Some(params), Some(JInt(1))))
        .unsafeRunSync()

    /** Bit `i % 8` of byte `i / 8` set for each cell `i`. */
    def mask(cells: Int*): JString =
      JString(hex(ByteString(Array.tabulate(16)(b => cells.filter(_ / 8 == b).map(i => 1 << (i % 8)).sum.toByte))))
    def answer(cells: Int*): JValue = JObject(
      "blob_cells" -> JArray(cells.map(i => JString(Counting.cells(i))).toList),
      "proofs" -> JArray(cells.map(i => JString(Counting.proofs(i))).toList)
    )

    "number the cells as go-ethereum and Lighthouse do" taggedAs UnitTest in {
      def cellsOf(selection: String) = ask(node(), JString(selection), Counting.versionedHash).result

      // Lighthouse's own test of its encoding
      cellsOf("0x81010000000000000100000000000080") shouldBe Some(JArray(List(answer(0, 7, 8, 64, 127))))
      cellsOf("0x03000000000000000000000000000000") shouldBe Some(JArray(List(answer(0, 1))))
      cellsOf("0x00000000000000000000000000000003") shouldBe Some(JArray(List(answer(120, 121))))
    }

    "answer the blob and proof of the execution-apis' example" taggedAs UnitTest in {
      hex(Counting.versionedHash) shouldBe "0x01d50a91f3d499e2edd1fed6a705e0b3e0266a8f2d44762ef9914e69a01ec241"
      Counting.proofs.head shouldBe
        "0xae9b2667c9f319d225e4cd2d0ce2e0c7c21197593c351dd63013bf462e5746f04f15dab5916bc9b4c83945ddf5dac7f0"
    }

    "answer the cells asked for, of the blob and past it, with null in the place of a missing blob" taggedAs UnitTest in {
      for cells <- Seq(Seq(0, 7, 8, 63), Seq(64, 127), Seq(5, 100), Nil, 0 until 128) do
        ask(node(), mask(cells*), hash(9), Counting.versionedHash, Counting.versionedHash).result shouldBe
          Some(JArray(List(JNull, answer(cells*), answer(cells*))))
    }

    "answer the cells held of a blob the pool holds in part, with null in the place of the others" taggedAs UnitTest in {
      val holding = new Holding
      val body = networkForm(
        Nil,
        Seq(Counting.commitment),
        Counting.proofs.map(p => ByteString(org.bouncycastle.util.encoders.Hex.decode(p.drop(2)))),
        version = 1
      )
      def cell(i: Int) = ByteString(org.bouncycastle.util.encoders.Hex.decode(Counting.cells(i).drop(2)))
      holding.index.putPart(
        ByteString("c"),
        Seq(Counting.versionedHash),
        com.chipprbots.ethereum.transactions.BlobHolding
          .Sampled(body, 1, Seq(3, 70).map(i => i -> Seq(cell(i))).toMap, scala.collection.immutable.BitSet(3))
      )
      def cellsOf(cells: Int*) = ask(holding, mask(cells*), Counting.versionedHash).result
      cellsOf(3, 70) shouldBe Some(JArray(List(answer(3, 70))))
      cellsOf(3, 4) shouldBe Some(
        JArray(
          List(
            JObject(
              "blob_cells" -> JArray(List(JString(Counting.cells(3)), JNull)),
              "proofs" -> JArray(List(JString(Counting.proofs(3)), JNull))
            )
          )
        )
      )
      cellsOf(4) shouldBe Some(JArray(List(JNull)))
      holding.controller
        .handleRequest(blobsRequest("engine_getBlobsV3", List(hex(Counting.versionedHash))))
        .unsafeRunSync()
        .result shouldBe Some(JArray(List(JNull)))
    }

    "count a sidecar without cell proofs as missing" taggedAs UnitTest in {
      ask(node(), mask(0), hash(3)).result shouldBe Some(JArray(List(JNull)))
    }

    "answer null while the node is syncing and before Osaka" taggedAs UnitTest in {
      for holding <- Seq(node(synced = false), node(osaka = false)) do
        ask(holding, mask(0), Counting.versionedHash).result shouldBe Some(JNull)
    }

    "refuse a selection that is not 16 bytes with -32602" taggedAs UnitTest in {
      for wrong <- Seq(JString("0x03"), JString("0x" + "00" * 17), JInt(3), JNull) do
        ask(node(), wrong, Counting.versionedHash).error.map(_.code) shouldBe Some(-32602)
      val none = JsonRpcRequest("2.0", "engine_getBlobsV4", Some(JArray(List(JArray(Nil)))), Some(JInt(1)))
      node().controller.handleRequest(none).unsafeRunSync().error.map(_.code) shouldBe Some(-32602)
    }
  }

  "engine_getBlobsV2" should {

    "answer null for the whole response when a blob is missing, not a null per hash (B-198)" taggedAs UnitTest in {
      val hashes = List(
        "0x01" + "00" * 31,
        "0x01" + "ff" * 31
      )
      val response = controller.handleRequest(blobsRequest("engine_getBlobsV2", hashes)).unsafeRunSync()

      response.error shouldBe None
      response.result shouldBe Some(JNull)
    }

    "return an empty array for an empty hash list" taggedAs UnitTest in {
      val response = new Holding().ask(2)

      response.error shouldBe None
      response.result shouldBe Some(JArray(Nil))
    }

    "answer null, not [null], for a single requested hash" taggedAs UnitTest in {
      val hashes = List("0x01" + "ab" * 31)
      val response = controller.handleRequest(blobsRequest("engine_getBlobsV2", hashes)).unsafeRunSync()

      response.error shouldBe None
      response.result shouldBe Some(JNull)
    }

    "keep V1's per-hash nulls on engine_getBlobsV1" taggedAs UnitTest in {
      val hashes = List("0x01" + "00" * 31, "0x01" + "ff" * 31)
      val response = controller.handleRequest(blobsRequest("engine_getBlobsV1", hashes)).unsafeRunSync()

      response.error shouldBe None
      response.result shouldBe Some(JArray(List(JNull, JNull)))
    }
  }

  "Every engine_getBlobs version" should {

    "refuse more than 128 hashes with -38004, as go-ethereum does (B-477)" taggedAs UnitTest in {
      val hashes = (0 until 129).map(i => "0x01" + f"$i%064x".drop(2)).toList
      for method <- versions do
        val response = controller.handleRequest(blobsRequest(method, hashes)).unsafeRunSync()
        response.result shouldBe None
        response.error.map(_.code) shouldBe Some(-38004)
    }

    "serve exactly 128 hashes" taggedAs UnitTest in {
      val hashes = (0 until 128).map(i => "0x01" + f"$i%064x".drop(2)).toList
      for method <- versions do
        controller.handleRequest(blobsRequest(method, hashes)).unsafeRunSync().error shouldBe None
    }

    "refuse params that are not a list of hashes with -32602, not answer []" taggedAs UnitTest in {
      val notAList = JsonRpcRequest("2.0", "engine_getBlobsV2", Some(JArray(List(JString("0x01")))), Some(JInt(1)))
      val noParams = JsonRpcRequest("2.0", "engine_getBlobsV1", None, Some(JInt(1)))
      val shortHash = blobsRequest("engine_getBlobsV3", List("0x01"))
      for request <- Seq(notAList, noParams, shortHash) do
        controller.handleRequest(request).unsafeRunSync().error.map(_.code) shouldBe Some(-32602)
    }
  }

  "engine_exchangeCapabilities" should {

    "advertise the versions that are answered, and no other" taggedAs UnitTest in {
      val response = controller.handleRequest(capabilitiesRequest).unsafeRunSync()

      response.error shouldBe None
      val capabilities = response.result.get.asInstanceOf[JArray].arr.collect { case JString(s) => s }
      capabilities.filter(_.startsWith("engine_getBlobs")) shouldBe versions
    }
  }
