package com.chipprbots.ethereum.crypto.leansphincs

/** The leanSPHINCS parameter set, the one place it is written down.
  *
  * Source: ethereum/EthLib `EthLib/Cryptography/Sphincs/Constants.lean` at commit
  * f0e41b61ed6349f7ae35e8a4528c7da847bf27a8, the commit EIP-8141 (PR-12714 @ 75fa26cc) names for
  * `LEANSPHINCS_VERIFIER`. The parameters were scheduled to freeze on 2026-12-08 (PQ EL breakout); a change after that
  * is a re-pin: edit this object and the vectors under `crypto/src/test/resources/leansphincs/` together, nothing else.
  *
  * FORS of 24 trees of height 10 under a hypertree of WOTS+C keys, three layers of heights 8, 8 and 10 from the bottom;
  * Keccak-256 truncated to 16 bytes; 2^30 signatures per key.
  */
object LeanSphincsParams:

  /** The EthLib commit this parameter set and every vector in the tests come from. */
  val EthLibCommit: String = "f0e41b61ed6349f7ae35e8a4528c7da847bf27a8"

  /** `n`: bytes of a hash value, of `PK.seed` and of a Merkle node. */
  val N: Int = 16

  /** Bytes of an address `ADRS`: eight big-endian 32-bit words (FIPS 205 §4.2). */
  val AdrsLen: Int = 32

  /** Bytes of the signed message: a 256-bit digest. */
  val MessageLen: Int = 32

  /** Bytes of the randomizer `R`. */
  val RandomizerLen: Int = N

  /** Bytes of a WOTS+C counter, a big-endian 32-bit word. */
  val CounterLen: Int = 4

  /** WOTS+C: positions per chain (`2^w`, w = 2), chains per key and the target digit sum. */
  val ChainLength: Int = 4
  val Chains: Int = 64
  val TargetSum: Int = 128

  /** Hypertree: heights of the two lower layers and of the top layer. */
  val LowerHeight: Int = 8
  val TopHeight: Int = 10

  /** `h = h_0 + h_1 + h_2`. */
  val Height: Int = TopHeight + 2 * LowerHeight

  /** FORS: trees per instance and the height of each. */
  val ForsTrees: Int = 24
  val ForsHeight: Int = 10

  /** Message digest fields: FORS leaves, tree index and bottom leaf index, in bytes. */
  val MdBytes: Int = (ForsTrees * ForsHeight + 7) / 8
  val TreeIndexBytes: Int = (Height - LowerHeight + 7) / 8
  val LeafIndexBytes: Int = (LowerHeight + 7) / 8
  val DigestBytes: Int = MdBytes + TreeIndexBytes + LeafIndexBytes

  /** Keccak-256 calls `H_msg` makes. */
  val DigestCalls: Int = (DigestBytes + 32 - 1) / 32

  /** Bytes of a public key: `PK.seed || PK.root`. */
  val PublicKeySize: Int = 2 * N

  /** Bytes of one FORS tree's opening: the secret, then the path. */
  val TreeOpeningSize: Int = N + ForsHeight * N

  /** Bytes of one layer's signature of the given height: counter, chain values, path. */
  def layerSigSize(height: Int): Int = CounterLen + Chains * N + height * N

  /** Bytes of a signature: 7740. */
  val SignatureSize: Int =
    RandomizerLen + ForsTrees * TreeOpeningSize + 2 * layerSigSize(LowerHeight) + layerSigSize(TopHeight)

  /** The scheme's name, ASCII: the key-expansion tag and the `PRF_msg` context (signing only). */
  val SeedTag: Array[Byte] = "leanSPHINCS".getBytes(java.nio.charset.StandardCharsets.US_ASCII)

  // ── Address types (FIPS 205 §4.2, plus WOTS_ENC) ──
  val AdrsWotsHash: Int = 0
  val AdrsWotsPk: Int = 1
  val AdrsTree: Int = 2
  val AdrsForsTree: Int = 3
  val AdrsForsRoots: Int = 4
  val AdrsWotsPrf: Int = 5
  val AdrsForsPrf: Int = 6
  val AdrsWotsEnc: Int = 7
