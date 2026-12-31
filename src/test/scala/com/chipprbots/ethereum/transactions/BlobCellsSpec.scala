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
import com.chipprbots.ethereum.transactions.TxAdmission.KzgFailure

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

  it should "be made from the cells it sets" taggedAs UnitTest in {
    Seq(BlobCells.AllMask, BlobCells.DataMask, BlobCells.NoMask).foreach { mask =>
      BlobCells.maskOf(BlobCells.indices(mask)) shouldBe mask
    }
    BlobCells.indices(BlobCells.maskOf(Seq(127, 0, 2, 64))) shouldBe Vector(0, 2, 64, 127)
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

  // ---- blobs from part of their cells ---------------------------------------------------------------------------

  /** Another blob, whose cells at every index differ from those of `blob`. */
  private lazy val second: Array[Byte] =
    val b = blob.clone()
    (0 until 64).foreach(i => b(i * BlobCells.CellSize + 1) = (b(i * BlobCells.CellSize + 1) + 1 + i).toByte)
    b
  private lazy val (secondCells, secondProofs) = KzgCellProofs.computeCellsAndKzgProofs(second)
  private lazy val twoBlobs = Seq(ByteString(blob), ByteString(second))
  private lazy val twoCommitments = Seq(ByteString(commitment), ByteString(CKZG4844JNI.blobToKzgCommitment(second)))
  private lazy val twoBlobsProofs = (allProofs ++ secondProofs).map(ByteString(_)).toSeq

  /** Those cells of both blobs. */
  private def cellsAt(indices: Int*): Map[Int, Seq[ByteString]] =
    indices.map(i => i -> Seq(ByteString(allCells(i)), ByteString(secondCells(i)))).toMap

  /** `cells` with one byte of the second blob's cell `index` changed; still a field element. */
  private def spoiled(cells: Map[Int, Seq[ByteString]], index: Int): Map[Int, Seq[ByteString]] =
    val bytes = cells(index)(1).toArray[Byte]
    bytes(31) = (bytes(31) ^ 1).toByte
    cells.updated(index, cells(index).updated(1, ByteString(bytes)))

  "byIndex" should "give a Cells entry of several blobs by cell" taggedAs UnitTest in {
    val mask = ByteString(Array.tabulate[Byte](16)(i => if i == 0 then 0x05 else if i == 15 then 0x80.toByte else 0))
    BlobCells.byIndex(BlobCells.cellsOf(twoBlobs, mask), BlobCells.indices(mask), 2) shouldBe cellsAt(0, 2, 127)
    BlobCells.byIndex(Nil, Nil, 2) shouldBe empty
    an[IllegalArgumentException] should be thrownBy BlobCells.byIndex(Seq(ByteString(1)), Seq(0), 2)
  }

  "blobsFromAnyCells" should "rebuild the blobs from any 64 cells, or more" taggedAs UnitTest in {
    Seq[(String, Seq[Int])](
      "data only" -> (0 until 64),
      "parity only" -> (64 until 128),
      "every other one" -> (0 until 128 by 2),
      "all but one data cell, and one parity cell" -> ((0 until 63) :+ 127),
      "all" -> (0 until 128),
      "65, past the data cells" -> (30 until 95)
    ).foreach((name, indices) =>
      withClue(name)(BlobCells.blobsFromAnyCells(cellsAt(indices*), 2) shouldBe Right(twoBlobs))
    )
  }

  it should "refuse fewer than 64 distinct cells, or cells that are not of every blob or not of their size" taggedAs UnitTest in {
    BlobCells.blobsFromAnyCells(cellsAt((0 until 63)*), 2) should matchPattern { case Left(_: KzgFailure.Invalid) => }
    // an index that is no cell's does not count as one
    BlobCells.blobsFromAnyCells(cellsAt((0 until 63)*) + (128 -> cellsAt(0)(0)), 2) should matchPattern {
      case Left(_: KzgFailure.Invalid) =>
    }
    BlobCells.blobsFromAnyCells(cellsAt((0 until 64)*), 1) should matchPattern { case Left(_: KzgFailure.Invalid) => }
    val mixed = cellsAt((1 until 65)*)
    BlobCells.blobsFromAnyCells(mixed.updated(64, mixed(64).map(_.drop(1))), 2) should matchPattern {
      case Left(_: KzgFailure.Invalid) =>
    }
  }

  it should "give other blobs when one of the lowest 64 cells is wrong, and read no other" taggedAs UnitTest in {
    def rebuilt(cells: Map[Int, Seq[ByteString]]): Seq[ByteString] =
      BlobCells.blobsFromAnyCells(cells, 2).toOption.get
    Seq(spoiled(cellsAt((64 until 128)*), 70), spoiled(cellsAt((0 until 64)*), 3)).foreach { cells =>
      rebuilt(cells).head shouldBe twoBlobs.head
      rebuilt(cells)(1) should not be twoBlobs(1)
    }
    rebuilt(spoiled(cellsAt((30 until 95)*), 94)) shouldBe twoBlobs
  }

  it should "call cells that are not field elements invalid, not this node unable" taggedAs UnitTest in {
    val cells = cellsAt((64 until 128)*)
    val tooLarge = cells.updated(70, cells(70).updated(0, ByteString(Array.fill[Byte](BlobCells.CellSize)(-1))))
    BlobCells.blobsFromAnyCells(tooLarge, 2) should matchPattern { case Left(_: KzgFailure.Invalid) => }
  }

  "cellsVerified" should "accept the cells of the blobs, whichever they are, and no cells" taggedAs UnitTest in {
    Seq(Seq(0), Seq(127), Seq(3, 64, 90), 0 until 128, Seq.empty).foreach { indices =>
      BlobCells.cellsVerified(cellsAt(indices*), twoCommitments, twoBlobsProofs) shouldBe Right(true)
    }
  }

  it should "refuse a wrong cell, a cell at another's index, and a wrong proof of one asked about, only" taggedAs UnitTest in {
    val cells = cellsAt(3, 64, 90)
    BlobCells.cellsVerified(spoiled(cells, 64), twoCommitments, twoBlobsProofs) shouldBe Right(false)
    BlobCells.cellsVerified(Map(3 -> cells(64)), twoCommitments, twoBlobsProofs) shouldBe Right(false)
    BlobCells.cellsVerified(cells.view.mapValues(_.reverse).toMap, twoCommitments, twoBlobsProofs) shouldBe Right(false)
    // the second blob's proof 64 is that of its cell 65
    val wrongAt64 = twoBlobsProofs.updated(128 + 64, twoBlobsProofs(128 + 65))
    BlobCells.cellsVerified(cells, twoCommitments, wrongAt64) shouldBe Right(false)
    BlobCells.cellsVerified(cellsAt(3, 90), twoCommitments, wrongAt64) shouldBe Right(true)
  }

  it should "fail on a proof that is no curve point, and on counts that do not fit" taggedAs UnitTest in {
    val cells = cellsAt(3)
    val noPoint = twoBlobsProofs.updated(3, ByteString(Array.fill[Byte](48)(1)))
    Seq(
      BlobCells.cellsVerified(cells, twoCommitments, noPoint),
      BlobCells.cellsVerified(cells, twoCommitments, twoBlobsProofs.drop(1)),
      BlobCells.cellsVerified(Map(3 -> cells(3).take(1)), twoCommitments, twoBlobsProofs),
      BlobCells.cellsVerified(Map(128 -> cells(3)), twoCommitments, twoBlobsProofs)
    ).foreach(_ should matchPattern { case Left(_: KzgFailure.Invalid) => })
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

  it should "compute parity cells of at most the blob budget, however few cells the mask asks for" taggedAs UnitTest in {
    val full = networkForm(1)
    val hashes = (1 to 20).map(hash)
    val forms = hashes.map(_ -> full).toMap
    val oneParityCell = ByteString(Array.tabulate[Byte](16)(i => if i == 8 then 0x01 else 0))
    val parity = BlobCells.answer(hashes, forms, oneParityCell, maxCells = 1024, maxParityBlobs = 3)
    parity.map(_._1) shouldBe hashes.take(3)
    parity.foreach(_._2 should have size 1)
    // a tx that would take the reply past the budget ends it, as the size limit does
    BlobCells.answer(hashes, forms, oneParityCell, maxCells = 1024, maxParityBlobs = 0) shouldBe empty
    // data cells are slices: no budget
    BlobCells.answer(hashes, forms, BlobCells.DataMask, maxCells = 1024, maxParityBlobs = 0).size shouldBe 16
    BlobCells.MaxParityBlobsPerReply should be <= 12
  }

  // ---- what the receiver checks -----------------------------------------------------------------------------------

  private def sidecar(version: Int, proofs: Seq[ByteString] = allProofs.toSeq.map(ByteString(_))): BlobSidecar =
    BlobSidecar(version, Nil, Seq(ByteString(commitment)), proofs)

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
    val proof = ByteString(allProofs(0))
    TxAdmission.bloblessSidecarRejection(tx(1), sidecar(0, Seq(proof))) shouldBe None
    TxAdmission.bloblessSidecarRejection(tx(1), sidecar(1, Seq(proof))).isDefined shouldBe true
    // the right count, one proof not of its size
    TxAdmission.bloblessSidecarRejection(tx(1), sidecar(0, Seq(proof.drop(1)))).isDefined shouldBe true
    TxAdmission.bloblessSidecarRejection(tx(1), sidecar(0)).isDefined shouldBe true
    TxAdmission.bloblessSidecarRejection(tx(1), sidecar(2)).isDefined shouldBe true
    TxAdmission.bloblessSidecarRejection(tx(7), sidecar(1)).isDefined shouldBe true
    TxAdmission.dropsPeer(TxAdmission.bloblessSidecarRejection(tx(1), sidecar(0)).get) shouldBe true
    // it can never be included: no fault of the peer's, but its cells are not fetched
    val free = TxAdmission.bloblessSidecarRejection(tx(1).copy(maxFeePerBlobGas = 0), sidecar(1))
    free shouldBe Some(TxAdmission.Rejection.BlobFeeCapBelowMinimum(0))
    TxAdmission.dropsPeer(free.get) shouldBe false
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
