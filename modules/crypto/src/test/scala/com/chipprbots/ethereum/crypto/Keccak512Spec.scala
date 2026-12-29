package com.chipprbots.ethereum.crypto

import java.util.concurrent.Executors

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.*

import org.bouncycastle.crypto.digests.KeccakDigest
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.testing.Tags.*

/** B-1049: `kec512` hashes with one `KeccakDigest(512)` per thread, reset on entry, instead of one digest for the
  * process behind a lock. The Ethash seal check (`EthashUtils.calcDatasetItem`) is its caller, and seals are now
  * checked on several threads at once. The output must be byte-identical to a fresh `KeccakDigest(512)` per call, which
  * is what the locked digest gave (`doFinal` resets it).
  */
class Keccak512Spec extends AnyFlatSpec with Matchers:

  /** The oracle: a fresh digest per call. */
  private def oracle(input: Array[Byte]): Array[Byte] =
    val d = new KeccakDigest(512)
    val out = Array.ofDim[Byte](d.getDigestSize)
    d.update(input, 0, input.length)
    d.doFinal(out, 0)
    out

  private def input(t: Int, i: Int): Array[Byte] =
    Array.tabulate(((t * 31 + i) % 200) + 1)(j => ((t << 4) ^ (i + j)).toByte)

  "kec512" should "equal a fresh KeccakDigest(512) per call, on one thread" taggedAs (UnitTest, CryptoTest) in {
    kec512(Array.emptyByteArray) shouldBe oracle(Array.emptyByteArray)
    kec512(Array.emptyByteArray).length shouldBe 64
    // 64 bytes: the size calcDatasetItem hashes
    val sixtyFour = Array.tabulate(64)(i => (i * 7 + 3).toByte)
    kec512(sixtyFour) shouldBe oracle(sixtyFour)
    (0 until 500).foreach(i => kec512(input(0, i)) shouldBe oracle(input(0, i)))
  }

  it should "equal the oracle on many threads at once, with no bleed between them" taggedAs (
    UnitTest,
    CryptoTest
  ) in {
    val nThreads = 16
    val perThread = 2000
    val pool = Executors.newFixedThreadPool(nThreads)
    given ExecutionContext = ExecutionContext.fromExecutor(pool)
    try
      val futures: Seq[Future[Boolean]] = (0 until nThreads).map { t =>
        Future((0 until perThread).forall(i => java.util.Arrays.equals(kec512(input(t, i)), oracle(input(t, i)))))
      }
      Await.result(Future.sequence(futures), 60.seconds).foreach(_ shouldBe true)
    finally pool.shutdownNow()
  }
