package com.chipprbots.ethereum.transactions

import org.apache.pekko.util.ByteString

import com.typesafe.config.ConfigFactory
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.Fixtures
import com.chipprbots.ethereum.crypto
import com.chipprbots.ethereum.crypto.KzgTestSetup
import com.chipprbots.ethereum.domain.*
import com.chipprbots.ethereum.domain.BlockHeader.HeaderExtraFields.HefPostOlympia
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.transactions.BlobSidecarFixtures.*
import com.chipprbots.ethereum.transactions.FrameTestTxs.*
import com.chipprbots.ethereum.transactions.TxAdmission.Rejection
import com.chipprbots.ethereum.utils.BlockchainConfig

/** B-901, first slice: a blob-carrying EIP-8141 frame transaction submitted to this node is admitted with its sidecar
  * where `txPool.local-blob-frame-transactions` is on and type 0x06 is active. EIP-8141 @ 2a8d5a46 "Networking": the
  * wrapper "is validated with the same rules as EIP-7594: matching counts, `commitments` corresponding to
  * `blob_versioned_hashes` via `kzg_to_versioned_hash`, and cell proof verification". With the setting off, and on ETC
  * whatever it says, every refusal is the one it was. What the pool does with one is in
  * `FramePoolDirectEvaluationSpec`, the RPC in `EthTxServiceAdmissionSpec`, the payload in
  * `EngineApiFrameLenientBuildSpec`.
  */
// scalastyle:off magic.number
class FrameBlobLocalAdmissionSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  override def beforeAll(): Unit = KzgTestSetup.ensureLoaded()

  private val shipped = ConfigFactory.load()
  private def chain(name: String): BlockchainConfig =
    BlockchainConfig.fromRawConfig(shipped.getConfig(s"fukuii.blockchains.$name"))
  private val sepolia: BlockchainConfig = chain("sepolia")
  private val mordor: BlockchainConfig = chain("mordor")
  private val amsterdamTs: Long =
    sepolia.forkTimestamps.amsterdamTimestamp.getOrElse(fail("Sepolia's amsterdam-timestamp is not configured"))
  private val bogotaTs: Long = amsterdamTs + 1_000

  /** Sepolia with Bogotá scheduled after its Amsterdam. */
  private val bogota: BlockchainConfig =
    sepolia.copy(forkTimestamps = sepolia.forkTimestamps.copy(bogotaTimestamp = Some(bogotaTs)))

  private def headAt(ts: Long): BlockHeader = Fixtures.Blocks.ValidBlock.header.copy(
    number = BlockNumber(9_000_000),
    unixTimestamp = Timestamp(ts),
    gasLimit = GasAmount(60_000_000),
    extraFields = HefPostOlympia(Gwei)
  )
  private val bogotaHead: BlockHeader = headAt(bogotaTs + 12)

  private val key: AsymmetricCipherKeyPair = crypto.keyPairFromPrvKey(BigInt(0xb901))
  private val sender: Address = Address(key)

  private def bs(items: Seq[Array[Byte]]): Seq[ByteString] = items.map(ByteString(_))
  private lazy val blobs = Seq(blob(1), blob(2))
  private lazy val commitments = blobs.map(commitment)
  private lazy val proofs = blobs.flatMap(cellProofs)
  private lazy val hashes = commitments.map(versionedHash).toList
  private lazy val good = BlobSidecar(BlobSidecar.Version1, bs(blobs), bs(commitments), bs(proofs))

  private def frameTx(carrying: List[BlobVersionedHash], chainId: BigInt = sepolia.chainId.value): FrameTransaction =
    signed(key, chainId, Seq(selfVerify(), call()), blobs = carrying)

  /** TxAdmission.validateLocal, the path of eth_sendRawTransaction, for a funded sender. */
  private def admit(
      tx: FrameTransaction,
      sidecar: Option[BlobSidecar],
      on: Boolean = true,
      head: BlockHeader = bogotaHead,
      cfg: BlockchainConfig = bogota
  ): Either[Rejection, Address] =
    val accounts = Map(sender -> Account(balance = UInt256(BigInt(10).pow(24))))
    TxAdmission
      .validateLocal(SignedTransaction(tx), sidecar, head, accounts.get, _ => None, localBlobFrames = on)(using cfg)
      .map(_._1)

  private val notYet = Rejection.FrameNotYet("a blob-carrying frame transaction", "P8")

  "a blob-carrying frame tx submitted to this node" should "be admitted with a sidecar that verifies, where the setting is on" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    admit(frameTx(hashes), Some(good)) shouldBe Right(sender)
  }

  it should "be refused as before where the setting is off, with a sidecar or without" taggedAs UnitTest in {
    admit(frameTx(hashes), Some(good), on = false) shouldBe Left(notYet)
    admit(frameTx(hashes), None, on = false) shouldBe Left(notYet)
    // and off is what a caller that says nothing gets
    TxAdmission
      .validateLocal(
        SignedTransaction(frameTx(hashes)),
        Some(good),
        bogotaHead,
        _ => Some(Account(balance = UInt256(BigInt(10).pow(24)))),
        _ => None
      )(using bogota) shouldBe Left(notYet)
  }

  it should "be refused without its sidecar" taggedAs UnitTest in {
    admit(frameTx(hashes), None) shouldBe Left(Rejection.MissingSidecar)
  }

  it should "be refused with any wrapper version but 1, though a version-0 sidecar's proofs verify" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    val v0 = BlobSidecar(
      BlobSidecar.Version0,
      bs(blobs),
      bs(commitments),
      bs(blobs.zip(commitments).map { case (b, c) => blobProof(b, c) })
    )
    admit(frameTx(hashes), Some(v0)) shouldBe
      Left(Rejection.SidecarFormat("unexpected sidecar version, want: 1, got: 0"))
    admit(frameTx(hashes), Some(good.copy(version = 2))) shouldBe
      Left(Rejection.SidecarFormat("unexpected sidecar version, want: 1, got: 2"))
  }

  it should "carry at most the blobs the fork allows a transaction, six" taggedAs (UnitTest, CryptoTest) in {
    def repeated(n: Int) = (
      frameTx(List.fill(n)(hashes.head)),
      BlobSidecar(
        BlobSidecar.Version1,
        bs(Seq.fill(n)(blobs.head)),
        bs(Seq.fill(n)(commitments.head)),
        bs(Seq.fill(n)(proofs.take(128)).flatten)
      )
    )
    val (six, sidecarOfSix) = repeated(6)
    admit(six, Some(sidecarOfSix)) shouldBe Right(sender)
    val (seven, sidecarOfSeven) = repeated(7)
    admit(seven, Some(sidecarOfSeven)) shouldBe Left(Rejection.BlobLimitExceeded(7, 6))
  }

  it should "be refused when the blobs, commitments or cell proofs are not as many as its hashes say" taggedAs UnitTest in {
    val tx = frameTx(hashes)
    admit(tx, Some(good.copy(blobs = good.blobs.take(1)))) shouldBe
      Left(Rejection.BlobCountMismatch("invalid number of 1 blobs compared to 2 blob hashes"))
    // the form eth/72 sends, without its blobs, is no submission either
    admit(tx, Some(good.copy(blobs = Nil))) shouldBe
      Left(Rejection.BlobCountMismatch("invalid number of 0 blobs compared to 2 blob hashes"))
    admit(tx, Some(good.copy(commitments = good.commitments.take(1)))) shouldBe
      Left(Rejection.BlobCommitmentCount(1, 2))
    admit(tx, Some(good.copy(proofs = good.proofs.drop(1)))) shouldBe Left(Rejection.BlobProofCount(255, 256))
  }

  it should "be refused when a commitment does not hash to its versioned hash" taggedAs UnitTest in {
    admit(frameTx(hashes.reverse), Some(good)).left.toOption.map(_.getClass) shouldBe
      Some(Rejection.BlobHashMismatch(0, "", "").getClass)
  }

  it should "be refused when a cell proof does not verify" taggedAs (UnitTest, CryptoTest) in {
    val swapped = good.copy(proofs = good.proofs.drop(128) ++ good.proofs.take(128))
    admit(frameTx(hashes), Some(swapped)) shouldBe Left(Rejection.KzgVerification("invalid proof"))
    // the last cell's alone
    val last = good.copy(proofs = good.proofs.updated(255, good.proofs.head))
    admit(frameTx(hashes), Some(last)) shouldBe Left(Rejection.KzgVerification("invalid proof"))
  }

  it should "still meet the frame rules after its sidecar" taggedAs (UnitTest, CryptoTest) in {
    val tx = frameTx(hashes)
    val proof = tx.frames(0)
    val badClaim = tx.copy(frames =
      tx.frames.updated(0, proof.copy(data = proof.data.dropRight(1) ++ ByteString(proof.data.last ^ 1)))
    )
    admit(badClaim, Some(good)) shouldBe Left(Rejection.FrameClaim(0))
    val unrecognised = signed(key, sepolia.chainId.value, Seq(call()), blobs = hashes)
    admit(unrecognised, Some(good)).left.toOption.map(_.getClass) shouldBe Some(Rejection.FramePrefix("").getClass)
  }

  it should "wait for Bogotá, and never be taken on ETC, whatever the setting" taggedAs UnitTest in {
    admit(frameTx(hashes), Some(good), head = headAt(amsterdamTs + 12)) shouldBe
      Left(Rejection.TypeNotSupported(6, "Bogota"))
    admit(frameTx(hashes), Some(good), cfg = sepolia) shouldBe Left(Rejection.TypeNotSupported(6, "Bogota"))
    val mordorHead = Fixtures.Blocks.ValidBlock.header.copy(number = BlockNumber(10_000_000))
    val onMordor = frameTx(hashes, mordor.chainId.value)
    admit(onMordor, Some(good), head = mordorHead, cfg = mordor) shouldBe
      Left(Rejection.TypeNotSupported(6, "ETC Fork 2"))
    // the gate the pool asks as well
    TxAdmission.blobFramesTaken(true, bogotaHead.unixTimestamp)(using bogota) shouldBe true
    TxAdmission.blobFramesTaken(false, bogotaHead.unixTimestamp)(using bogota) shouldBe false
    TxAdmission.blobFramesTaken(true, Timestamp(bogotaTs - 1))(using bogota) shouldBe false
    TxAdmission.blobFramesTaken(true, bogotaHead.unixTimestamp)(using sepolia) shouldBe false
    val mordorWithBogota =
      mordor.copy(forkTimestamps = mordor.forkTimestamps.copy(bogotaTimestamp = Some(bogotaTs)))
    TxAdmission.blobFramesTaken(true, bogotaHead.unixTimestamp)(using mordorWithBogota) shouldBe false
  }

  "a frame tx without blobs" should "be admitted as before, the setting on or off" taggedAs UnitTest in {
    admit(frameTx(Nil), None) shouldBe Right(sender)
    admit(frameTx(Nil), None, on = false) shouldBe Right(sender)
  }

  // a peer's frame transaction and one a reorganisation takes back come to the frame rules this way
  "the frame rules" should "refuse a blob-carrying frame tx whose sidecar no one vouches for" taggedAs UnitTest in {
    given BlockchainConfig = bogota
    val at = ForkPoint.admission(bogotaHead)
    FramePoolAdmission.admission(frameTx(hashes), at) shouldBe Left(notYet)
    FramePoolAdmission.preClaimAdmission(frameTx(hashes), at) shouldBe Left(notYet)
    FramePoolAdmission.admission(frameTx(hashes), at, sidecarVerified = true).isRight shouldBe true
  }
