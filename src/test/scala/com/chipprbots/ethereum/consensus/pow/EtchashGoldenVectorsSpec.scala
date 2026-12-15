package com.chipprbots.ethereum.consensus.pow

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

import org.apache.pekko.util.ByteString

import org.bouncycastle.util.encoders.Hex
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import com.chipprbots.ethereum.blockchain.sync.snap.PowHeaderFixtures
import com.chipprbots.ethereum.consensus.pow.validators.EthashBlockHeaderValidator
import com.chipprbots.ethereum.consensus.validators.BlockHeaderValid
import com.chipprbots.ethereum.crypto.kec256
import com.chipprbots.ethereum.domain.BlockHeader
import com.chipprbots.ethereum.testing.Tags.*
import com.chipprbots.ethereum.utils.BlockchainConfig

/** Spec 031 S1 (T006): golden Etchash vectors on both sides of the ECIP-1099 activation and of an epoch boundary, for
  * Mordor and ETC mainnet, through the shared [[EthashCacheProvider]].
  *
  * '''Headers.''' Real mined headers from the repository's chain fixtures (`src/test/resources/mordor/`,
  * `src/test/resources/etc/`, fetched with `eth_getBlockByNumber`; `PowHeaderFixtures.load` rebuilds each header and
  * requires its block hash):
  *
  *   - Mordor 2,519,999 / 2,520,000: ECIP-1099 activation (`mordor-chain.conf` `ecip1099-block-number = 2520000`); 30k
  *     epoch 83 -> 60k epoch 42; `headers-2519996-2520004.txt`.
  *   - Mordor 5,519,999 / 5,520,000: a 60k epoch boundary, 91 -> 92; `headers-fork-boundaries.txt`.
  *   - ETC 2,999,999 / 3,000,000: a 30k epoch boundary, 99 -> 100; `etc/headers-fork-boundaries.txt`.
  *   - ETC 11,699,999 / 11,700,000: ECIP-1099 activation (`etc-chain.conf` `ecip1099-block-number = 11700000`); 30k
  *     epoch 389 -> 60k epoch 195; `etc/headers-fork-boundaries.txt`.
  *
  * '''Where each pinned value comes from.'''
  *   - `seed`, `cacheBytes`, `cacheSha256`: core-geth v1.12.23's own cache. `geth makecache --epoch.length
  *     <30000|60000> <block> <dir>` wrote `cache-R23-<epoch>-<seed[0..8]>`; the 8-byte magic was dropped and the rest
  *     is the cache as little-endian uint32 words. Its size is `cacheBytes` and its SHA-256 is `cacheSha256`; the epoch
  *     and seed prefix in its name match `epoch` and `seed`. The full 32-byte seed was computed by an independent (pure
  *     Python, not fukuii) Keccak over core-geth's `seedHash` formula, and agrees with that prefix.
  *   - `mixDigest`: the header's on-chain `mixHash`. core-geth's `verifySeal` recomputed it with `hashimotoLight` when
  *     it accepted the block, and the chain carries it.
  *   - `sealHash`, `result`: computed by the same independent Python Keccak/RLP from the header's fields: `sealHash =
  *     keccak256(rlp(header without mixHash and nonce))` (it also reproduces the block hash with them), `result =
  *     keccak256(keccak512(sealHash ++ nonce little-endian) ++ mixDigest)`, core-geth's last `hashimoto` step. The
  *     result is at most `2^256 / difficulty` for each block. No tool here returns core-geth's `result` directly: it is
  *     fixed by the chain's mix digest, and is a regression pin for `hashimotoLight`'s second output.
  */
class EtchashGoldenVectorsSpec extends AnyFlatSpec with Matchers:

  private case class Vector(
      number: Long,
      epoch: Long,
      seed: String,
      cacheBytes: Long,
      cacheSha256: String,
      sealHash: String,
      mixDigest: String,
      result: String
  )

  // scalastyle:off line.size.limit
  private val mordor: Seq[Vector] = Seq(
    Vector(
      2_519_999L,
      83L,
      "cc55dae5d4738f1350d80a23aed0b0b0049085afc24eca54277a4ce9600ff670",
      27_655_744L,
      "50278796cbb2b578a2ff7490384dbef934ff4a477a199a2bcb49eaf76149c222",
      "a6c2b217cb59ffa54a0242cc0feb4b610cb625d141beb0801377845746c15229",
      "bc52154f336bd47d4df1c368b2f006e2467f3fb70ca390de033f4bae3cddad7e",
      "0000000c5b371f3caac6b1c5befbf4cfe3192b0897279153a7a5106fcc4dc1c0"
    ),
    Vector(
      2_520_000L,
      42L,
      "002440e15267eebdf06fa7fe5aee5ccff445967925a90ecce6429aef7f8feb1f",
      22_281_536L,
      "91f44346b3760320ab91e62c5f2575e8e33d3ffcf3fd518bdb40d09fe8df447e",
      "1daa29fe169a6cc79e79bd74aab63c129eff3930523db0354f8c5b0e13e9ca0f",
      "39011629c12c4a4ac120a6dae392c43088c2e8955513f7158cdf4b37766d323d",
      "000000021e892aa429a3ad1e9e59b848563919791b5702739f2e4235c81d5740"
    ),
    Vector(
      5_519_999L,
      91L,
      "5683748fa7f53897f1e1a80a8a321d3693761838135be37d1d132c0cd3d7d937",
      28_700_864L,
      "faa7adbf7be635a533557293ed2b2eda0b401db1f4492ca3dcc67753b660e96d",
      "c0b6fe0124a3ec2d123e9f848cbb55ffb861d205d54804434f9b5f14a66f4223",
      "8bb8c8977e1b0426f9b5239b991a387f75c05e7e3667b97382e949c2c89550cf",
      "00000399be6b58f19939287d8342334decfff48df36496b48a2b68ffae9b43b1"
    ),
    Vector(
      5_520_000L,
      92L,
      "ee63422e92cf28183646f59a751579cce4e676242da40ec068bf1c3a940099b9",
      28_835_648L,
      "2eb66624257188ab8b930822f712e593d67ba4a4b627a25efc31d522ba3f77a8",
      "7b24f827183cd4c1fef5e955b3fe46c836f7fb40b016fc911a7cb36b0e1caf81",
      "3f342441602066e7b3bf18494c55850c3553308f9d1f77f463534dede46efad8",
      "00000364794a2f3f2c65003bd3376452842c47b992fccc5c74ec1eef1ad7382d"
    )
  )

  private val etc: Seq[Vector] = Seq(
    Vector(
      2_999_999L,
      99L,
      "0b76b368a8d6ffc412b0a9c200db9bc890b33f9bce78eee5e7244f9299f6cf62",
      29_752_256L,
      "f4fb6f56cfabb1b3e843b286d314f3f54513673094e31f531348a4d072932c5d",
      "53f1e60e097f18f7ad4a5e70bbfc067e8d6e8d460e71587617e9bec49b213dfd",
      "0c60b676fe8f68b73e55f9a1c7dd10c918e7831d1b03240bcecbfe98cb6ea278",
      "00000000000bf832c132e52049bd4e5167b4e5347b10e31ca550862a12e42abb"
    ),
    Vector(
      3_000_000L,
      100L,
      "71a56feffb6f10ea9d76e1a9464eb0abd86e4349ae98fb794923a65b650282a3",
      29_882_816L,
      "3c6eceb3dc89916311837eace8d86a41dd84f5d9f8e1b1c1fdbeb024adbabadf",
      "afd7186f4276da2d15116b686d0b0dd64bc2213004bddebd494e77e2500f7ad7",
      "020cc568e0d7bd5680981711386a560726bac39b413fb2206b8f3510f4e7e0c7",
      "0000000000025dbd536ce0e070ee283aa8c7c750f3486fe83ba88821194b8214"
    ),
    Vector(
      11_699_999L,
      389L,
      "82232565de6c6216a88e3d3b4a49c8ad5e5913b731e78c93c7e29e50b9f0743f",
      67_763_776L,
      "c0d08fa8c542a1acc198b8c5d4c45d4282f84c50de8fa465132993ac4f04d58e",
      "e8731c4279ea06ebef88c39e59a187149bb0566b64740b7150c890491569f5da",
      "a23759fcb19a0f3bd5a48bcb1f3e1b1ae8020c030e96f9f711ae1ade122e85f8",
      "000000000002d2cd2570c09f56b1d84740de05d576b3d282a8f49861f4f80bfe"
    ),
    Vector(
      11_700_000L,
      195L,
      "e79f0f63030bf691445c2b9d0266b24a9619e355194067f2ad2c73a8e0a26c65",
      42_334_912L,
      "3c1486b5d21e822289111a32eff3ad0ac7cebc7d62d1c8f79ac8a88576dde53a",
      "b7fe8a02f0ab33c406a8c3e06798d76a976b6bba71caf160c457567dc127045f",
      "5f688fe8043392fd60d661edd5744dcb3d557042d3e472e7a708294c34216fb8",
      "00000000000017278904dcdfafb400dce168398e74eb0ebaa36880203861585f"
    )
  )
  // scalastyle:on line.size.limit

  private def hex(b: ByteString): String = Hex.toHexString(b.toArray)

  /** SHA-256 of the cache as little-endian uint32 words, as core-geth dumps it, without one big byte array. */
  private def cacheSha256(cache: Array[Int]): String =
    val md = MessageDigest.getInstance("SHA-256")
    val buf = ByteBuffer.allocate(1 << 16).order(ByteOrder.LITTLE_ENDIAN)
    var i = 0
    while i < cache.length do
      if buf.remaining() < 4 then
        md.update(buf.array(), 0, buf.position())
        buf.clear()
      buf.putInt(cache(i))
      i += 1
    md.update(buf.array(), 0, buf.position())
    Hex.toHexString(md.digest())

  private def check(name: String, headers: IndexedSeq[BlockHeader], config: BlockchainConfig, vectors: Seq[Vector])(
      ecip1099: Long
  ): Unit =
    config.forkBlockNumbers.ecip1099BlockNumber.toLong shouldBe ecip1099
    val provider = new EthashCacheProvider()
    vectors.foreach { v =>
      withClue(s"$name block ${v.number}: ") {
        val header = headers.find(_.number.value == BigInt(v.number)).get
        EthashUtils.epoch(v.number, ecip1099) shouldBe v.epoch
        hex(EthashUtils.seed(v.number, ecip1099)) shouldBe v.seed

        val light = provider.forBlock(v.number, ecip1099)
        light.epoch shouldBe v.epoch
        hex(light.seed) shouldBe v.seed
        light.cache.length.toLong * 4 shouldBe v.cacheBytes
        cacheSha256(light.cache) shouldBe v.cacheSha256

        val sealHash = kec256(BlockHeader.getEncodedWithoutNonce(header))
        Hex.toHexString(sealHash) shouldBe v.sealHash
        hex(header.mixHash.value) shouldBe v.mixDigest

        val pow = EthashUtils.hashimotoLight(sealHash, header.nonce.toArray, light.dagSize, light.cache)
        hex(pow.mixHash) shouldBe v.mixDigest
        hex(pow.difficultyBoundary) shouldBe v.result
        EthashUtils.checkDifficulty(header.difficulty.value, pow) shouldBe true

        // and the seal validator, which takes its cache from the shared provider, accepts the header
        EthashBlockHeaderValidator.validateHeader(header)(using config) shouldBe Right(BlockHeaderValid)
      }
    }

  "Etchash on Mordor" should "match the core-geth cache, the chain's mix digest and the pinned result across ECIP-1099 and a 60k epoch boundary" taggedAs (
    UnitTest,
    ConsensusTest,
    SlowTest
  ) in {
    val headers = PowHeaderFixtures.acrossEcip1099 ++ PowHeaderFixtures.mordorForkBoundaries
    check("Mordor", headers, PowHeaderFixtures.mordorConfig, mordor)(2_520_000L)
  }

  "Etchash on ETC mainnet" should "match the core-geth cache, the chain's mix digest and the pinned result across ECIP-1099 and a 30k epoch boundary" taggedAs (
    UnitTest,
    ConsensusTest,
    SlowTest
  ) in {
    check("ETC", PowHeaderFixtures.etcForkBoundaries, PowHeaderFixtures.etcConfig, etc)(11_700_000L)
  }
