package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import ethereum.ckzg4844.CKZG4844JNI
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.crypto.KzgCellProofs
import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.Cells.*
import com.chipprbots.ethereum.network.p2p.messages.ETHPackets.GetCells.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.testing.Tags.UnitTest

/** EIP-8070 (eth/72 sparse blobpool): the custody bitmap, the blob-less form, the cells that stand in for the blobs,
  * and the cell messages' wire bytes.
  */
class BlobCellsSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  override def beforeAll(): Unit = KzgTestSetup.ensureLoaded()

  /** A valid blob with no repeated cell: every 32-byte field element has a zero first byte (below the BLS modulus). */
  private lazy val blob: Array[Byte] =
    val b = new Array[Byte](CKZG4844JNI.BYTES_PER_BLOB)
    b.indices.foreach(i => b(i) = if i % 32 == 0 then 0 else ((i * 31 + i / 7) & 0xff).toByte)
    b

  private lazy val (allCells, allProofs) = KzgCellProofs.computeCellsAndKzgProofs(blob)
  private lazy val commitment: Array[Byte] = CKZG4844JNI.blobToKzgCommitment(blob)

  private def hash(b: Int): ByteString = ByteString(Array.fill[Byte](32)(b.toByte))

  // ---- the custody bitmap: 16 bytes, bit i % 8 of byte i / 8 is cell i (go-ethereum CustodyBitmap) ----------------------

  "the custody bitmap" should "number cells from the low bit of the first byte" taggedAs UnitTest in {
    BlobCells.indices(
      ByteString(Array.tabulate[Byte](16)(i => if i == 0 then 0x05 else if i == 15 then 0x80.toByte else 0))
    ) shouldBe
      Vector(0, 2, 127)
  }

  it should "select every cell for the all-ones mask, the first half for the data mask, none for the empty one" taggedAs UnitTest in {
    BlobCells.indices(BlobCells.AllMask) shouldBe (0 until 128)
    BlobCells.indices(BlobCells.DataMask) shouldBe (0 until 64)
    BlobCells.indices(BlobCells.NoMask) shouldBe empty
    BlobCells.AllMask.length shouldBe 16
    BlobCells.wellFormed(BlobCells.DataMask) shouldBe true
    BlobCells.wellFormed(ByteString(new Array[Byte](15))) shouldBe false
  }

  // ---- cells ----------------------------------------------------------------------------------------------------

  "a data cell" should "be the matching slice of the blob, as the c-kzg cell is" taggedAs UnitTest in {
    (0 until BlobCells.DataCellsPerBlob).foreach { i =>
      ByteString(allCells(i)) shouldBe ByteString(blob).slice(i * BlobCells.CellSize, (i + 1) * BlobCells.CellSize)
    }
  }

  "cellsOf" should "give the data cells of a blob without KZG, blob-major, and the others from KZG" taggedAs UnitTest in {
    val other = blob.clone()
    other(33) = 9
    val data = BlobCells.cellsOf(Seq(ByteString(blob), ByteString(other)), BlobCells.DataMask)
    data should have size 128
    data.take(64) shouldBe allCells.take(64).map(ByteString(_)).toSeq
    BlobCells.blobsFromDataCells(data, 2) shouldBe Seq(ByteString(blob), ByteString(other))

    val extension = BlobCells.cellsOf(Seq(ByteString(blob)), BlobCells.AllMask)
    extension shouldBe allCells.map(ByteString(_)).toSeq
    val sparse =
      BlobCells.cellsOf(Seq(ByteString(blob)), ByteString(Array.tabulate[Byte](16)(i => if i == 8 then 0x01 else 0)))
    sparse shouldBe Seq(ByteString(allCells(64)))
  }

  // ---- the blob-less form ---------------------------------------------------------------------------------------

  private def networkForm(version: Int): ByteString =
    val commitments = RLPList(RLPValue(commitment))
    val body = RLPList(RLPValue(Array[Byte](1, 2, 3)), RLPValue(Array[Byte](4)))
    val blobs = RLPList(RLPValue(blob))
    val proofs =
      if version == 1 then RLPList(allProofs.toSeq.map(RLPValue(_))*) else RLPList(RLPValue(allProofs(0)))
    val items =
      if version == 1 then Seq(body, RLPValue(Array[Byte](1)), blobs, commitments, proofs)
      else Seq(body, blobs, commitments, proofs)
    ByteString(0x03.toByte) ++ ByteString(rlp.encode(RLPList(items*)))

  "stripBlobs" should "make the blobs field the RLP empty list and keep everything else, in both wrappers" taggedAs UnitTest in {
    for version <- Seq(0, 1) do
      val full = networkForm(version)
      val stripped = BlobCells.stripBlobs(full).toOption.get
      val blobsAt = if version == 1 then 2 else 1
      val items = rlp.rawDecodeExact(stripped.drop(1).toArray).asInstanceOf[RLPList].items
      items(blobsAt) shouldBe RLPList()
      // 0xc0, not the empty string 0x80
      rlp.encode(items(blobsAt)) shouldBe Array(0xc0.toByte)
      val original = rlp.rawDecodeExact(full.drop(1).toArray).asInstanceOf[RLPList].items
      // RLPValue holds an Array, so compare the encodings
      items.patch(blobsAt, Nil, 1).map(i => rlp.encode(i).toSeq) shouldBe
        original.patch(blobsAt, Nil, 1).map(i => rlp.encode(i).toSeq)
      stripped.head shouldBe 0x03.toByte
      stripped.length should be < full.length - 131072
      // and the whole form is back once the blobs are
      BlobCells.withBlobs(stripped, Seq(ByteString(blob))).toOption.get shouldBe full
  }

  it should "refuse what is not a blob tx network wrapper" taggedAs UnitTest in {
    BlobCells.stripBlobs(ByteString.empty).isLeft shouldBe true
    BlobCells
      .stripBlobs(ByteString(0x03.toByte) ++ ByteString(rlp.encode(RLPList(RLPValue(Array[Byte](1))))))
      .isLeft shouldBe true
  }

  // ---- answering a GetCells -------------------------------------------------------------------------------------

  "answer" should "leave out a hash it holds no blobs of, keep request order, and stop past the cell limit" taggedAs UnitTest in {
    val full = networkForm(1)
    val blobless = BlobCells.stripBlobs(full).toOption.get
    val forms = Map(hash(1) -> full, hash(2) -> blobless, hash(3) -> full)
    val answered = BlobCells.answer(Seq(hash(3), hash(9), hash(2), hash(1)), forms, BlobCells.DataMask, maxCells = 64)
    // hash 3 fills the limit (64 cells); hash 9 is unknown, hash 2 has no blobs; hash 1 is past the limit
    answered.map(_._1) shouldBe Seq(hash(3))
    answered.head._2 should have size 64

    val both = BlobCells.answer(Seq(hash(3), hash(1)), forms, BlobCells.DataMask, maxCells = 1024)
    both.map(_._1) shouldBe Seq(hash(3), hash(1))
  }

  // ---- what the receiver checks -----------------------------------------------------------------------------------

  private def sidecar(version: Int, proofs: Seq[ByteString] = allProofs.toSeq.map(ByteString(_))): BlobSidecar =
    BlobSidecar(version, Nil, Seq(ByteString(commitment)), proofs)

  "cellsRejection" should "accept the data cells of a version-1 sidecar" taggedAs UnitTest in {
    val cells = BlobCells.cellsOf(Seq(ByteString(blob)), BlobCells.DataMask)
    TxAdmission.cellsRejection(sidecar(1), BlobCells.indices(BlobCells.DataMask), cells) shouldBe None
  }

  it should "refuse a cell that does not prove against the commitment, and the peer that sent it" taggedAs UnitTest in {
    val cells = BlobCells.cellsOf(Seq(ByteString(blob)), BlobCells.DataMask)
    val corrupted = cells.updated(5, ByteString(cells(5).toArray.updated(31, (cells(5)(31) ^ 1).toByte)))
    val rejection = TxAdmission.cellsRejection(sidecar(1), BlobCells.indices(BlobCells.DataMask), corrupted)
    rejection.map(_.isInstanceOf[TxAdmission.Rejection.CellProofVerification]) shouldBe Some(true)
    TxAdmission.dropsPeer(rejection.get) shouldBe true
  }

  it should "refuse a cell served against another cell's index" taggedAs UnitTest in {
    val cells = BlobCells.cellsOf(Seq(ByteString(blob)), BlobCells.DataMask)
    val swapped = cells.updated(0, cells(1)).updated(1, cells(0))
    TxAdmission.cellsRejection(sidecar(1), BlobCells.indices(BlobCells.DataMask), swapped) should not be None
  }

  it should "leave a version-0 sidecar to its blob proof, which has no cell proofs" taggedAs UnitTest in {
    TxAdmission.cellsRejection(sidecar(0), BlobCells.indices(BlobCells.DataMask), Nil) shouldBe None
  }

  "bloblessSidecarRejection" should "accept the proof count its version calls for, and refuse any other" taggedAs UnitTest in {
    import com.chipprbots.ethereum.domain.*
    val hashes = List(BlobVersionedHash(hash(1)))
    def tx(n: Int) = BlobTransaction(
      chainId = 1,
      nonce = 0,
      maxPriorityFeePerGas = 1,
      maxFeePerGas = 1,
      gasLimit = GasAmount(21000),
      receivingAddress = Some(Address(42)),
      value = 0,
      payload = ByteString.empty,
      accessList = Nil,
      maxFeePerBlobGas = 1,
      blobVersionedHashes = List.fill(n)(hashes.head)
    )
    TxAdmission.bloblessSidecarRejection(tx(1), sidecar(1)) shouldBe None
    TxAdmission.bloblessSidecarRejection(tx(1), sidecar(0, Seq(hash(2)))) shouldBe None
    TxAdmission.bloblessSidecarRejection(tx(1), sidecar(1, Seq(hash(2)))).isDefined shouldBe true
    TxAdmission.bloblessSidecarRejection(tx(1), sidecar(0)).isDefined shouldBe true
    TxAdmission.bloblessSidecarRejection(tx(1), sidecar(2)).isDefined shouldBe true
    TxAdmission.bloblessSidecarRejection(tx(7), sidecar(1)).isDefined shouldBe true
    TxAdmission.dropsPeer(TxAdmission.bloblessSidecarRejection(tx(1), sidecar(0)).get) shouldBe true
  }

  // ---- wire bytes, written out from the spec's schemas ----------------------------------------------------------------

  "GetCells" should "encode as [request_id, [hash...], cell_mask] and decode back" taggedAs UnitTest in {
    val msg = ETHPackets.GetCells(BigInt(1), Seq(hash(0x11)), BlobCells.DataMask)
    // f4 = list of 52: 01 (id) | e1 = list of 33 {a0 + 32 x 11} | 90 + 8 x ff + 8 x 00 (mask)
    val expected = "f4" + "01" + "e1" + "a0" + "11" * 32 + "90" + "ff" * 8 + "00" * 8
    org.bouncycastle.util.encoders.Hex.toHexString(msg.toBytes) shouldBe expected
    org.bouncycastle.util.encoders.Hex.decode(expected).toGetCells shouldBe msg
  }

  "Cells" should "encode as [request_id, [hash...], [[cell...]...], cell_mask] and decode back" taggedAs UnitTest in {
    val cell = ByteString(Array.fill[Byte](2048)(0x22))
    val msg = ETHPackets.Cells(BigInt(2), Seq(hash(0x11)), Seq(Seq(cell)), BlobCells.AllMask)
    val hex = org.bouncycastle.util.encoders.Hex.toHexString(msg.toBytes)
    // f9 083d = list of 2109: 02 (id) | e1 a0 11..11 (hashes) | f9 0806 = list of 2054 holding f9 0803 = list of 2051
    // holding b9 0800 = a 2048-byte string | 90 + 16 bytes (mask)
    hex should startWith("f9" + "083d" + "02" + "e1a0" + "11" * 32 + "f90806" + "f90803" + "b90800" + "22" * 4)
    hex should endWith("90" + "ff" * 16)
    org.bouncycastle.util.encoders.Hex.decode(hex).toCells shouldBe msg
  }
