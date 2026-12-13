package com.chipprbots.ethereum.consensus.engine

import java.security.SecureRandom

import org.apache.pekko.util.ByteString

import ethereum.ckzg4844.CKZG4844JNI
import org.scalatest.BeforeAndAfterAll
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.KzgCellProofs
import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.rlp
import com.chipprbots.ethereum.rlp.RLPList
import com.chipprbots.ethereum.rlp.RLPValue
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig
import com.chipprbots.ethereum.utils.Config

// scalastyle:off magic.number
/** The blobsBundle a built payload carries, and when EIP-7594 cell proofs are computed for it.
  *
  * Cell proofs cost one c-kzg `computeCellsAndKzgProofs` per blob, and only a BlobsBundleV2 reader uses them
  * (engine_getPayloadV5, Osaka onwards; the testing_* namespace). Computing them for every Cancun/Prague payload made
  * each 6-blob build take ~4.3 s on hive `In-Order Consecutive Payload Execution (Cancun)`, and ten such builds ran the
  * test out of its 60 s budget.
  */
class EngineApiBlobsBundleSpec extends AnyWordSpec with Matchers with BeforeAndAfterAll:

  override def beforeAll(): Unit = KzgTestSetup.ensureLoaded()

  implicit private val blockchainConfig: BlockchainConfig = Config.blockchains.blockchainConfig

  // buildBlobsBundle reads nothing but its arguments.
  private val service = new EngineApiService(null, null, null, null, None)(using null, null)

  private val zeroBlob = Array.fill[Byte](CKZG4844JNI.BYTES_PER_BLOB)(0) // all-zero field elements: a valid blob
  private val commitment = Array.fill[Byte](48)(0xc0.toByte) // carried verbatim, never checked here
  private val proof = Array.fill[Byte](48)(0xc1.toByte)

  private val blobTx: SignedTransaction =
    val chainId = blockchainConfig.chainId.value
    SignedTransaction.sign(
      BlobTransaction(
        chainId,
        0,
        BigInt(1),
        BigInt(1000),
        GasAmount(100000),
        Some(Address(ByteString(Array.fill(20)(0x16.toByte)))),
        0,
        ByteString.empty,
        Nil,
        BigInt(1),
        List(BlobVersionedHash(ByteString(Array(0x01.toByte) ++ Array.fill(31)(0.toByte))))
      ),
      crypto.generateKeyPair(new SecureRandom()),
      Some(chainId)
    )

  /** EIP-4844 network form: 0x03 || rlp([tx_payload_body, blobs, commitments, proofs]). */
  private val networkBytes: Map[ByteString, ByteString] =
    val body = rlp.encode(
      RLPList(
        RLPValue(Array.empty[Byte]),
        RLPList(RLPValue(zeroBlob)),
        RLPList(RLPValue(commitment)),
        RLPList(RLPValue(proof))
      )
    )
    Map(blobTx.hash.value -> ByteString(0x03.toByte +: body))

  // An EIP-7594 (version 1) sidecar: [tx, 1, blobs, commitments, cell_proofs], with a real commitment and proofs.
  private lazy val realCommitment: Array[Byte] = CKZG4844JNI.blobToKzgCommitment(zeroBlob)
  private lazy val cellProofs: Seq[Array[Byte]] = KzgCellProofs.computeCellsAndKzgProofs(zeroBlob)._2.toSeq
  private lazy val v1BlobTx: SignedTransaction =
    val chainId = blockchainConfig.chainId.value
    SignedTransaction.sign(
      BlobTransaction(
        chainId,
        1,
        BigInt(1),
        BigInt(1000),
        GasAmount(100000),
        Some(Address(ByteString(Array.fill(20)(0x16.toByte)))),
        0,
        ByteString.empty,
        Nil,
        BigInt(1),
        List(BlobVersionedHash(ByteString(0x01.toByte) ++ ByteString(crypto.sha256(realCommitment).drop(1))))
      ),
      crypto.generateKeyPair(new SecureRandom()),
      Some(chainId)
    )
  private lazy val v1NetworkBytes: Map[ByteString, ByteString] =
    val body = rlp.encode(
      RLPList(
        RLPValue(Array.empty[Byte]),
        RLPValue(Array[Byte](1)),
        RLPList(RLPValue(zeroBlob)),
        RLPList(RLPValue(realCommitment)),
        RLPList(cellProofs.map(RLPValue(_))*)
      )
    )
    Map(v1BlobTx.hash.value -> ByteString(0x03.toByte +: body))

  /** The bundle's commitments, as versioned hashes, against every versioned hash of the payload's blob txs. */
  private def agrees(bundle: BlobsBundleData, txs: Seq[SignedTransaction]): Unit =
    val payloadHashes = txs.flatMap(_.tx match
      case bt: BlobTransaction => bt.blobVersionedHashes.map(_.value)
      case _                   => Nil
    )
    bundle.blobs.size shouldBe payloadHashes.size
    bundle.commitments.size shouldBe payloadHashes.size

  "buildBlobsBundle on an EIP-7594 (version 1) sidecar (#1629 S0b)" should {

    "carry its blobs and commitments, and per-blob (not cell) proofs for a pre-Osaka (getPayloadV3/V4) payload" taggedAs (
      UnitTest,
      CryptoTest
    ) in {
      val txs = Seq(blobTx, v1BlobTx)
      val bundle = service.buildBlobsBundle(txs, networkBytes ++ v1NetworkBytes, withCellProofs = false)
      agrees(bundle, txs)
      bundle.commitments.last shouldBe ByteString(realCommitment)
      bundle.commitments.map(c => ByteString(0x01.toByte) ++ ByteString(crypto.sha256(c.toArray).drop(1))).last shouldBe
        v1BlobTx.tx.asInstanceOf[BlobTransaction].blobVersionedHashes.head.value
      bundle.proofs shouldBe Seq(
        ByteString(proof),
        ByteString(CKZG4844JNI.computeBlobKzgProof(zeroBlob, realCommitment))
      )
      bundle.cellProofsPerBlob shouldBe empty
    }

    "carry CELLS_PER_EXT_BLOB cell proofs per blob for a getPayloadV5 payload, and no cell proofs as V1 proofs" taggedAs (
      SlowTest,
      CryptoTest
    ) in {
      val bundle = service.buildBlobsBundle(Seq(v1BlobTx), v1NetworkBytes, withCellProofs = true)
      agrees(bundle, Seq(v1BlobTx))
      bundle.blobs shouldBe Seq(ByteString(zeroBlob))
      bundle.cellProofsPerBlob shouldBe Seq(cellProofs.map(ByteString(_)))
      bundle.proofs shouldBe empty
    }
  }

  "buildBlobsBundle" should {

    "carry the pool's sidecar and compute no cell proofs for a pre-Osaka payload" taggedAs UnitTest in {
      val bundle = service.buildBlobsBundle(Seq(blobTx), networkBytes, withCellProofs = false)
      bundle.blobs shouldBe Seq(ByteString(zeroBlob))
      bundle.commitments shouldBe Seq(ByteString(commitment))
      bundle.proofs shouldBe Seq(ByteString(proof))
      bundle.cellProofsPerBlob shouldBe empty
    }

    "compute CELLS_PER_EXT_BLOB cell proofs per blob when a BlobsBundleV2 reader needs them" taggedAs (
      SlowTest,
      CryptoTest
    ) in {
      val bundle = service.buildBlobsBundle(Seq(blobTx), networkBytes, withCellProofs = true)
      bundle.blobs shouldBe Seq(ByteString(zeroBlob))
      bundle.cellProofsPerBlob.map(_.size) shouldBe Seq(KzgCellProofs.CELLS_PER_EXT_BLOB)
      bundle.cellProofsPerBlob.flatten.foreach(_.size shouldBe KzgCellProofs.BYTES_PER_PROOF)
    }

    "always compute them for the testing_* namespace, which answers BlobsBundleV2 on every fork" taggedAs (
      SlowTest,
      CryptoTest
    ) in {
      service.blobsBundleFor(Seq(blobTx), networkBytes).cellProofsPerBlob.map(_.size) shouldBe
        Seq(KzgCellProofs.CELLS_PER_EXT_BLOB)
    }
  }

  /** A service whose c-kzg proof computations all fail as c-kzg does without its trusted setup, and are counted. */
  private class NoKzgService extends EngineApiService(null, null, null, null, None)(using null, null):
    val computed = new java.util.concurrent.atomic.AtomicInteger(0)
    override def computeCellProofs(blob: ByteString): Seq[ByteString] =
      computed.incrementAndGet()
      throw new RuntimeException("Trusted Setup is not loaded.")
    override def computeBlobProof(blob: ByteString, commitment: ByteString): ByteString =
      computed.incrementAndGet()
      throw new RuntimeException("Trusted Setup is not loaded.")

  /** EIP-7594 `verify_cell_kzg_proof_batch` of a bundle's cell proofs against its commitments. */
  private def cellProofsVerify(bundle: BlobsBundleData): Boolean =
    KzgCellProofs.verifyCellProofs(
      bundle.blobs.map(_.toArray),
      bundle.commitments.map(_.toArray),
      bundle.cellProofsPerBlob.flatten.map(_.toArray)
    )

  // B-910: a version-1 sidecar's cell proofs were verified against its commitments on the way in (the pool's admission,
  // the testing_* namespace's check), so the bundle serves them as held, as go-ethereum's BlockToExecutableData does.
  "buildBlobsBundle's cell proofs (B-910)" should {

    "be a version-1 sidecar's own, byte for byte, and verify against its commitments" taggedAs (
      UnitTest,
      CryptoTest
    ) in {
      val bundle = service.buildBlobsBundle(Seq(v1BlobTx), v1NetworkBytes, withCellProofs = true)
      bundle.cellProofsPerBlob.flatten shouldBe cellProofs.map(ByteString(_))
      cellProofsVerify(bundle) shouldBe true
    }

    "be served without any proof computation for a version-1 sidecar" taggedAs (UnitTest, CryptoTest) in {
      val noKzg = new NoKzgService
      val bundle = noKzg.buildBlobsBundle(Seq(v1BlobTx), v1NetworkBytes, withCellProofs = true)
      bundle.cellProofsPerBlob.flatten shouldBe cellProofs.map(ByteString(_))
      noKzg.computed.get shouldBe 0
    }

    "be computed, and verify, for a version-0 sidecar held across the Osaka boundary" taggedAs (
      SlowTest,
      CryptoTest
    ) in {
      val forms = Map(
        blobTx.hash.value -> com.chipprbots.ethereum.transactions.BlobSidecarFixtures.v0Form(
          Transaction.Type03,
          Seq(zeroBlob),
          Seq(realCommitment),
          Seq(CKZG4844JNI.computeBlobKzgProof(zeroBlob, realCommitment))
        )
      )
      val bundle = service.buildBlobsBundle(Seq(blobTx), forms, withCellProofs = true)
      bundle.cellProofsPerBlob.map(_.size) shouldBe Seq(KzgCellProofs.CELLS_PER_EXT_BLOB)
      cellProofsVerify(bundle) shouldBe true
    }

    "blame a version-1 sidecar whose cell-proof count is not CELLS_PER_EXT_BLOB a blob" taggedAs UnitTest in {
      // one proof short
      val forms = Map(
        v1BlobTx.hash.value -> com.chipprbots.ethereum.transactions.BlobSidecarFixtures.v1Form(
          Transaction.Type03,
          Seq(zeroBlob),
          Seq(realCommitment),
          cellProofs.drop(1)
        )
      )
      val fault = intercept[BlobsBundleFault](service.buildBlobsBundle(Seq(v1BlobTx), forms, withCellProofs = true))
      fault.getMessage should include("holds 127 cell proofs, want 128")
      fault.culprit shouldBe Some(v1BlobTx.hash)
    }

    // B-903 review N5(b): c-kzg failing for want of its trusted setup is no transaction's fault
    "blame no transaction when c-kzg cannot run at all" taggedAs UnitTest in {
      val noKzg = new NoKzgService
      val fault =
        intercept[BlobsBundleFault](noKzg.buildBlobsBundle(Seq(blobTx), networkBytes, withCellProofs = true))
      fault.getMessage should include("Trusted Setup is not loaded")
      fault.culprit shouldBe None
    }
  }

  // EIP-8141 "Blob handling" (B-741): a frame tx's blobs are named by the payload's versioned hashes as a type-3 tx's
  // are, so the bundle carries them in block order; its sidecar is the EIP-7594 form under the frame type byte.
  private lazy val oneBlob: Array[Byte] = zeroBlob.updated(31, 1.toByte) // field element 1: a valid, distinct blob
  private lazy val oneCommitment: Array[Byte] = CKZG4844JNI.blobToKzgCommitment(oneBlob)
  // its first field element past the BLS modulus: no proof can be computed for it
  private val invalidBlob: Array[Byte] = Array.fill[Byte](CKZG4844JNI.BYTES_PER_BLOB)(0xff.toByte)

  private def frameTx(nonce: Int, hashes: List[BlobVersionedHash]): SignedTransaction =
    SignedTransaction(
      FrameTransaction(
        chainId = blockchainConfig.chainId.value,
        nonceKeys = Vector.empty,
        nonce = nonce,
        sender = Address(ByteString(Array.fill[Byte](20)(0x51))),
        frames = Vector(Frame(Frame.ModeSender, 0, None, 50000, 0, 0, ByteString.empty)),
        maxFee = BigInt(10).pow(15),
        maxPriorityFeePerGas = 1,
        blobVersionedHashes = hashes
      )
    )

  private lazy val blobFrame: SignedTransaction =
    frameTx(0, List(BlobVersionedHash(ByteString(0x01.toByte) ++ ByteString(crypto.sha256(oneCommitment).drop(1)))))
  private lazy val plainFrame: SignedTransaction = frameTx(1, Nil)

  /** The EIP-7594 form under `txType`: txType || rlp([tx, 1, [blob], [commitment], cell_proofs]). */
  private def v1Form(txType: Byte, blob: Array[Byte], c: Array[Byte]): ByteString =
    val proofs = Seq.fill(KzgCellProofs.CELLS_PER_EXT_BLOB)(RLPValue(Array.fill[Byte](48)(0xc2.toByte)))
    ByteString(
      txType +: rlp.encode(
        RLPList(
          RLPValue(Array.empty[Byte]),
          RLPValue(Array[Byte](1)),
          RLPList(RLPValue(blob)),
          RLPList(RLPValue(c)),
          RLPList(proofs*)
        )
      )
    )

  private def versionedHashes(txs: Seq[SignedTransaction]): Seq[ByteString] =
    txs.flatMap(stx => Transaction.blobVersionedHashes(stx.tx).map(_.value))

  "buildBlobsBundle on an EIP-8141 frame transaction (B-741)" should {

    "carry a blob-carrying frame tx's blobs in block order, lined up with the payload's versioned hashes" taggedAs (
      UnitTest,
      CryptoTest
    ) in {
      val txs = Seq(v1BlobTx, plainFrame, blobFrame)
      val forms = v1NetworkBytes + (blobFrame.hash.value -> v1Form(FrameTransaction.Type, oneBlob, oneCommitment))
      val bundle = service.buildBlobsBundle(txs, forms, withCellProofs = false)
      bundle.blobs shouldBe Seq(ByteString(zeroBlob), ByteString(oneBlob))
      bundle.commitments shouldBe Seq(ByteString(realCommitment), ByteString(oneCommitment))
      bundle.commitments.map(c => ByteString(0x01.toByte) ++ ByteString(crypto.sha256(c.toArray).drop(1))) shouldBe
        versionedHashes(txs)
      bundle.proofs shouldBe Seq(
        ByteString(CKZG4844JNI.computeBlobKzgProof(zeroBlob, realCommitment)),
        ByteString(CKZG4844JNI.computeBlobKzgProof(oneBlob, oneCommitment))
      )
    }

    "put the frame tx's blobs first when it comes first in the block" taggedAs (UnitTest, CryptoTest) in {
      val txs = Seq(blobFrame, v1BlobTx)
      val forms = v1NetworkBytes + (blobFrame.hash.value -> v1Form(FrameTransaction.Type, oneBlob, oneCommitment))
      service.buildBlobsBundle(txs, forms, withCellProofs = false).blobs shouldBe
        Seq(ByteString(oneBlob), ByteString(zeroBlob))
    }

    "take no blobs for a frame tx with no blob versioned hashes, whatever the map holds for it" taggedAs UnitTest in {
      val forms = Map(plainFrame.hash.value -> v1Form(FrameTransaction.Type, oneBlob, oneCommitment))
      val bundle = service.buildBlobsBundle(Seq(plainFrame), forms, withCellProofs = false)
      bundle shouldBe BlobsBundleData(Nil, Nil, Nil, Nil)
    }

    "not read a frame tx's blobs from a sidecar held under another type byte, and fail the bundle" taggedAs UnitTest in {
      val forms = Map(blobFrame.hash.value -> v1Form(Transaction.Type03, oneBlob, oneCommitment))
      val fault = intercept[BlobsBundleFault](service.buildBlobsBundle(Seq(blobFrame), forms, withCellProofs = false))
      fault.getMessage should include(blobFrame.hash.toHex.stripPrefix("0x"))
      fault.getMessage should include("network form of a type-0x06")
    }
  }

  // B-754: a bundle that would not cover every versioned hash of its payload is a fault of this node, never a quiet
  // omission. selectFromPool keeps every such tx out of a build from the pool (EngineApiBlobTransactionRulesSpec).
  "buildBlobsBundle on a sidecar it cannot use (B-754)" should {

    "fail for a blob tx whose sidecar is not held" taggedAs UnitTest in {
      val fault = intercept[BlobsBundleFault](service.buildBlobsBundle(Seq(blobTx), Map.empty, withCellProofs = false))
      fault.getMessage should include("no sidecar is held")
      fault.getMessage should include(blobTx.hash.toHex.stripPrefix("0x"))
      // B-903: the tx's own; a payload build leaves it out
      fault.culprit shouldBe Some(blobTx.hash)
    }

    "fail for a sidecar that does not decode" taggedAs UnitTest in {
      val forms = Map(blobTx.hash.value -> ByteString(0x03.toByte, 0xc0.toByte))
      intercept[BlobsBundleFault](
        service.buildBlobsBundle(Seq(blobTx), forms, withCellProofs = false)
      ).getMessage should
        include("does not decode")
    }

    "fail when a blob's EIP-4844 proof cannot be computed (pre-Osaka bundle of a version-1 sidecar)" taggedAs (
      UnitTest,
      CryptoTest
    ) in {
      val forms = Map(blobFrame.hash.value -> v1Form(FrameTransaction.Type, invalidBlob, oneCommitment))
      intercept[BlobsBundleFault](
        service.buildBlobsBundle(Seq(blobFrame), forms, withCellProofs = false)
      ).getMessage should
        include("EIP-4844 blob proof computation failed")
    }

    "fail when a blob's cell proofs cannot be computed, rather than carry an empty list for it" taggedAs (
      UnitTest,
      CryptoTest
    ) in {
      // version 0: its cell proofs are computed (a version-1 sidecar's are served as held, B-910)
      val forms = Map(
        blobFrame.hash.value -> com.chipprbots.ethereum.transactions.BlobSidecarFixtures
          .v0Form(FrameTransaction.Type, Seq(invalidBlob), Seq(oneCommitment), Seq(proof))
      )
      val fault = intercept[BlobsBundleFault](service.buildBlobsBundle(Seq(blobFrame), forms, withCellProofs = true))
      fault.getMessage should include("EIP-7594 cell-proof computation failed")
      // B-903: c-kzg refuses the blob as an argument (C_KZG_BADARGS), so the fault is the tx's own
      fault.culprit shouldBe Some(blobFrame.hash)
    }

    "name the transaction whose blob c-kzg refuses, not the one before it (B-903)" taggedAs (UnitTest, CryptoTest) in {
      val forms = v1NetworkBytes + (blobFrame.hash.value -> v1Form(FrameTransaction.Type, invalidBlob, oneCommitment))
      intercept[BlobsBundleFault](
        service.buildBlobsBundle(Seq(v1BlobTx, blobFrame), forms, withCellProofs = false)
      ).culprit shouldBe Some(blobFrame.hash)
    }

    "leave a sidecarless blob tx out of a testing_* bundle (handed in canonical form), as before" taggedAs UnitTest in {
      service.blobsBundleFor(Seq(blobTx), Map.empty) shouldBe BlobsBundleData(Nil, Nil, Nil, Nil)
    }
  }
